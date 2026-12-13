package com.kvs.crm.campaign.upload;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

/**
 * Reads an uploaded Excel or CSV file for a broadcast (plan 26, phase 1). Pure Java: no Spring, no database, so the
 * rules are tested on their own. The file is read once and not kept; the caller stores the rows.
 *
 * <p>Limits, all refusals (never a cut-short read): 5 MB, 5,000 data rows (the header and blank rows do not count),
 * 50 columns, 500 characters a cell. Formulas are read as the value Excel last saved (nothing is calculated).
 */
public final class UploadReader {

    public static final int MAX_BYTES = 5 * 1024 * 1024;
    public static final int MAX_DATA_ROWS = 5000;
    public static final int MAX_COLUMNS = 50;
    static final int MAX_CELL_CHARS = 500;
    private static final int MAX_NAME_CHARS = 100;

    /** Header words for the phone column (English, and Hindi in Unicode escapes so the source stays ASCII) */
    private static final List<String> PHONE_WORDS = List.of(
            "phone", "mobile", "whatsapp", "number", "contact", "cell",
            "फ़ोन", // फ़ोन
            "फोन", // फोन
            "मोबाइल", // मोबाइल
            "नंबर", // नंबर
            "संपर्क"); // संपर्क
    /** Header words for the name column */
    private static final List<String> NAME_WORDS = List.of(
            "name", "customer", "patient", "client",
            "नाम", // नाम
            "मरीज़", // मरीज़
            "मरीज", // मरीज
            "ग्राहक", // ग्राहक
            "रोगी"); // रोगी

    static {
        // Untrusted .xlsx: POI refuses a zip that expands far beyond its size, and an entry or text that is too large
        ZipSecureFile.setMinInflateRatio(0.01);
        ZipSecureFile.setMaxEntrySize(64L * 1024 * 1024);
        ZipSecureFile.setMaxTextSize(32L * 1024 * 1024);
    }

    /** A non-blank line of the file: its row number in the file, and its cells as text */
    private record Line(int number, List<String> cells) {}

    private record Grid(List<String> sheetNames, String sheetName, List<Line> lines) {}

    private UploadReader() {}

    /**
     * Reads the bytes of an upload.
     *
     * @param requestedSheet the sheet to read when the file has several visible ones; the first visible sheet if null or unknown
     * @param phoneColumn a column chosen by the user (zero-based); the guess is used when null or out of range
     * @param nameColumn a column chosen by the user (zero-based); the guess is used when null or out of range
     */
    public static UploadReadResult read(byte[] bytes, String requestedSheet, Integer phoneColumn, Integer nameColumn) {
        try {
            UploadFormat format = UploadSniffer.detect(bytes);
            Grid grid = format == UploadFormat.CSV ? readCsv(bytes) : readWorkbook(bytes, requestedSheet);
            return interpret(format, grid, phoneColumn, nameColumn);
        } catch (UploadRefused refused) {
            return UploadReadResult.refused(refused.error);
        } catch (RuntimeException e) {
            // Any other failure on untrusted bytes is an unreadable file, not a server error
            return UploadReadResult.refused(UploadError.UNREADABLE);
        }
    }

    private static Grid readCsv(byte[] bytes) {
        String text = UploadSniffer.decodeText(bytes);
        CSVFormat format = CSVFormat.DEFAULT.builder()
                .setDelimiter(UploadSniffer.delimiter(text))
                // Empty lines stay as records, so a row's number is its line in the file (blank rows are skipped below)
                .setIgnoreEmptyLines(false)
                .setIgnoreSurroundingSpaces(true)
                .build();
        List<Line> lines = new ArrayList<>();
        try (CSVParser parser = CSVParser.parse(text, format)) {
            for (CSVRecord record : parser) {
                List<String> cells = new ArrayList<>(record.size());
                for (String value : record) {
                    cells.add(clean(value));
                }
                if (!isBlank(cells)) {
                    addLine(lines, (int) record.getRecordNumber(), cells);
                }
            }
        } catch (IOException | IllegalStateException | IllegalArgumentException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
        return new Grid(List.of(), null, lines);
    }

    private static Grid readWorkbook(byte[] bytes, String requestedSheet) {
        try (Workbook workbook = openWorkbook(bytes)) {
            List<Integer> visible = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                if (!workbook.isSheetHidden(i) && !workbook.isSheetVeryHidden(i)) {
                    visible.add(i);
                    names.add(workbook.getSheetName(i));
                }
            }
            if (visible.isEmpty()) {
                throw new UploadRefused(UploadError.NO_VISIBLE_SHEET);
            }
            int pick = requestedSheet == null ? -1 : names.indexOf(requestedSheet);
            if (pick < 0) {
                pick = 0;
            }
            Sheet sheet = workbook.getSheetAt(visible.get(pick));
            List<Line> lines = new ArrayList<>();
            for (Row row : sheet) {
                List<String> cells = new ArrayList<>();
                for (Cell cell : row) {
                    String text = clean(textOf(cell));
                    if (text.isEmpty()) {
                        continue;
                    }
                    int column = cell.getColumnIndex();
                    if (column >= MAX_COLUMNS) {
                        throw new UploadRefused(UploadError.TOO_MANY_COLUMNS);
                    }
                    while (cells.size() <= column) {
                        cells.add("");
                    }
                    cells.set(column, text);
                }
                if (!isBlank(cells)) {
                    addLine(lines, row.getRowNum() + 1, cells);
                }
            }
            return new Grid(names, names.get(pick), lines);
        } catch (IOException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
    }

    private static Workbook openWorkbook(byte[] bytes) {
        try {
            return WorkbookFactory.create(new ByteArrayInputStream(bytes));
        } catch (EncryptedDocumentException e) {
            throw new UploadRefused(UploadError.PASSWORD_PROTECTED);
        } catch (IOException | RuntimeException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
    }

    /** Keeps the header and up to {@link #MAX_DATA_ROWS} data rows; one more line refuses the whole file */
    private static void addLine(List<Line> lines, int number, List<String> cells) {
        if (lines.size() >= MAX_DATA_ROWS + 1) {
            throw new UploadRefused(UploadError.TOO_MANY_ROWS);
        }
        lines.add(new Line(number, cells));
    }

    private static UploadReadResult interpret(UploadFormat format, Grid grid, Integer phoneOverride, Integer nameOverride) {
        List<Line> lines = grid.lines();
        if (lines.isEmpty()) {
            return UploadReadResult.refused(UploadError.EMPTY);
        }
        int width = lines.stream().mapToInt(line -> line.cells().size()).max().orElse(0);
        if (width > MAX_COLUMNS) {
            return UploadReadResult.refused(UploadError.TOO_MANY_COLUMNS);
        }

        // A header row is the first row when none of its cells is a phone number
        boolean hasHeader = lines.get(0).cells().stream().noneMatch(PhoneNumbers::looksLikePhone);
        List<Line> dataLines = hasHeader ? lines.subList(1, lines.size()) : lines;
        if (dataLines.size() > MAX_DATA_ROWS) {
            return UploadReadResult.refused(UploadError.TOO_MANY_ROWS);
        }

        List<String> columns = new ArrayList<>(width);
        for (int c = 0; c < width; c++) {
            String label = hasHeader ? cell(lines.get(0).cells(), c) : "";
            columns.add(label.isEmpty() ? columnName(c) : label);
        }
        List<List<String>> table = new ArrayList<>(dataLines.size());
        List<Integer> rowNumbers = new ArrayList<>(dataLines.size());
        for (Line line : dataLines) {
            table.add(padded(line.cells(), width));
            rowNumbers.add(line.number());
        }
        return classify(format, grid.sheetNames(), grid.sheetName(), columns, hasHeader, rowNumbers, table, phoneOverride, nameOverride);
    }

    /**
     * Classifies the rows of an upload again, from the cells stored when it was read (plan 26, phase 2). The columns and the
     * header flag are the ones read at upload; the phone and name columns may be changed. Gives the same rows as a fresh read
     * of the file with the same column choices.
     */
    public static UploadReadResult rederive(List<String> columns, boolean hasHeader, List<UploadRow> stored,
                                            Integer phoneOverride, Integer nameOverride) {
        int width = columns.size();
        List<List<String>> table = new ArrayList<>(stored.size());
        List<Integer> rowNumbers = new ArrayList<>(stored.size());
        for (UploadRow row : stored) {
            table.add(padded(row.cells(), width));
            rowNumbers.add(row.rowNumber());
        }
        return classify(null, List.of(), null, columns, hasHeader, rowNumbers, table, phoneOverride, nameOverride);
    }

    private static UploadReadResult classify(UploadFormat format, List<String> sheetNames, String sheetName, List<String> columns,
                                             boolean hasHeader, List<Integer> rowNumbers, List<List<String>> table,
                                             Integer phoneOverride, Integer nameOverride) {
        int width = columns.size();
        Integer phoneCol = validColumn(phoneOverride, width);
        if (phoneCol == null) {
            phoneCol = guessPhone(columns, table, width);
        }
        Integer nameCol = validColumn(nameOverride, width);
        if (nameCol == null) {
            nameCol = guessName(columns, phoneCol, width);
        }

        List<UploadRow> rows = new ArrayList<>(table.size());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < table.size(); i++) {
            List<String> cells = table.get(i);
            int rowNumber = rowNumbers.get(i);
            String raw = phoneCol == null ? "" : cells.get(phoneCol);
            String name = nameCol == null ? "" : clip(cells.get(nameCol), MAX_NAME_CHARS);
            PhoneNumbers.Result result = PhoneNumbers.normalize(raw);
            if (!result.valid()) {
                rows.add(new UploadRow(rowNumber, raw, null, name, UploadRow.State.INVALID, reasonOf(result.problem()), cells));
            } else if (!seen.add(result.e164())) {
                rows.add(new UploadRow(rowNumber, raw, result.e164(), name, UploadRow.State.DUPLICATE, UploadRow.Reason.REPEATED, cells));
            } else {
                rows.add(new UploadRow(rowNumber, raw, result.e164(), name, UploadRow.State.READY, UploadRow.Reason.NONE, cells));
            }
        }
        return new UploadReadResult(null, format, sheetNames, sheetName, columns, hasHeader, phoneCol, nameCol, rows);
    }

    /** The column whose header names a phone and that holds phone numbers; else the column with the most of them */
    private static Integer guessPhone(List<String> columns, List<List<String>> table, int width) {
        for (int c = 0; c < width; c++) {
            if (containsAny(columns.get(c), PHONE_WORDS) && phoneLikeCount(table, c) > 0) {
                return c;
            }
        }
        int best = -1;
        int bestCount = 0;
        for (int c = 0; c < width; c++) {
            int count = phoneLikeCount(table, c);
            if (count > bestCount) {
                best = c;
                bestCount = count;
            }
        }
        // Only when at least half the data rows hold a phone number, so a stray number column is not taken
        return bestCount > 0 && bestCount * 2 >= table.size() ? best : null;
    }

    private static Integer guessName(List<String> columns, Integer phoneCol, int width) {
        for (int c = 0; c < width; c++) {
            if (!Objects.equals(c, phoneCol) && containsAny(columns.get(c), NAME_WORDS)) {
                return c;
            }
        }
        return null;
    }

    private static int phoneLikeCount(List<List<String>> table, int column) {
        int count = 0;
        for (List<String> row : table) {
            if (PhoneNumbers.looksLikePhone(row.get(column))) {
                count++;
            }
        }
        return count;
    }

    private static UploadRow.Reason reasonOf(PhoneNumbers.Problem problem) {
        return switch (problem) {
            case EMPTY -> UploadRow.Reason.NO_PHONE;
            case SHORTENED_BY_SPREADSHEET -> UploadRow.Reason.SHORTENED_BY_SPREADSHEET;
            case NOT_A_PHONE -> UploadRow.Reason.NOT_A_PHONE;
        };
    }

    /** Text of a cell. Numbers are written in full, never in scientific form or with a locale's separators */
    private static String textOf(Cell cell) {
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> numberText(cell.getNumericCellValue());
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            case FORMULA -> switch (cell.getCachedFormulaResultType()) {
                case NUMERIC -> numberText(cell.getNumericCellValue());
                case STRING -> cell.getStringCellValue();
                default -> "";
            };
            default -> "";
        };
    }

    private static String numberText(double value) {
        if (!Double.isFinite(value)) {
            return "";
        }
        // Double.toString gives the shortest text that reads back as the same double, which is every digit of a phone number
        return new BigDecimal(Double.toString(value)).toPlainString();
    }

    private static String columnName(int index) {
        StringBuilder letters = new StringBuilder();
        for (int n = index + 1; n > 0; n = (n - 1) / 26) {
            letters.insert(0, (char) ('A' + (n - 1) % 26));
        }
        return "Column " + letters;
    }

    private static Integer validColumn(Integer column, int width) {
        return column != null && column >= 0 && column < width ? column : null;
    }

    private static boolean containsAny(String label, List<String> words) {
        String lower = label.toLowerCase(Locale.ROOT);
        return words.stream().anyMatch(lower::contains);
    }

    private static List<String> padded(List<String> cells, int width) {
        List<String> out = new ArrayList<>(width);
        out.addAll(cells);
        while (out.size() < width) {
            out.add("");
        }
        return out;
    }

    private static String cell(List<String> cells, int index) {
        return index < cells.size() ? cells.get(index) : "";
    }

    private static boolean isBlank(List<String> cells) {
        return cells.stream().allMatch(String::isEmpty);
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return clip(value.replace(" ", " ").replace("​", "").trim(), MAX_CELL_CHARS);
    }

    private static String clip(String value, int max) {
        return value.length() > max ? value.substring(0, max) : value;
    }
}
