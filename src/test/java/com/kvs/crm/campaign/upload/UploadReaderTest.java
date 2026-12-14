package com.kvs.crm.campaign.upload;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.crypt.Encryptor;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.SheetVisibility;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/** Reads real files built here (POI writes them, plain bytes make the CSV and the refusals). Nothing is committed as a binary. */
class UploadReaderTest {

    private static final String RAJESH = "राजेश"; // राजेश
    private static final String NAAM = "नाम"; // नाम
    private static final String PHONE_HI = "फ़ोन नंबर"; // फ़ोन नंबर

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static UploadReadResult readCsv(String text) {
        return UploadReader.read(utf8(text), null, null, null);
    }

    private static byte[] workbookBytes(Workbook workbook) throws Exception {
        try (workbook) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    // ---- CSV ----

    @Test
    void csvWithHeaderFindsTheColumnsAndClassifiesEachRow() {
        UploadReadResult result = readCsv("Name,Mobile,City\n"
                + "Asha Verma,98765 43210,Pune\n"
                + "Ravi,12345,Pune\n"
                + "Meena,+91 98765 43211,Delhi\n"
                + "Asha again,9876543210,Pune\n");

        assertThat(result.ok()).isTrue();
        assertThat(result.format()).isEqualTo(UploadFormat.CSV);
        assertThat(result.hasHeader()).isTrue();
        assertThat(result.columns()).containsExactly("Name", "Mobile", "City");
        assertThat(result.phoneColumn()).isEqualTo(1);
        assertThat(result.nameColumn()).isEqualTo(0);
        assertThat(result.rows()).hasSize(4);
        assertThat(result.rows().get(0).state()).isEqualTo(UploadRow.State.READY);
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
        assertThat(result.rows().get(0).name()).isEqualTo("Asha Verma");
        assertThat(result.rows().get(0).rowNumber()).isEqualTo(2);
        assertThat(result.rows().get(1).state()).isEqualTo(UploadRow.State.INVALID);
        assertThat(result.rows().get(1).reason()).isEqualTo(UploadRow.Reason.NOT_A_PHONE);
        assertThat(result.rows().get(2).phone()).isEqualTo("+919876543211");
        assertThat(result.rows().get(3).state()).isEqualTo(UploadRow.State.DUPLICATE);
        assertThat(result.rows().get(3).reason()).isEqualTo(UploadRow.Reason.REPEATED);
        assertThat(result.count(UploadRow.State.READY)).isEqualTo(2);
    }

    @Test
    void headerlessFileIsDetectedAndPhoneFoundByContent() {
        UploadReadResult result = readCsv("Ravi,9876543210\nAsha,98765 43211\n");

        assertThat(result.hasHeader()).isFalse();
        assertThat(result.columns()).containsExactly("Column A", "Column B");
        assertThat(result.phoneColumn()).isEqualTo(1);
        assertThat(result.nameColumn()).isNull();
        assertThat(result.rows()).hasSize(2);
        assertThat(result.rows().get(0).rowNumber()).isEqualTo(1);
        assertThat(result.count(UploadRow.State.READY)).isEqualTo(2);
    }

    @Test
    void hindiHeadersWithSemicolonsAndUtf8BomAreRead() {
        String text = NAAM + ";" + PHONE_HI + "\n" + RAJESH + ";9876543210\n";
        byte[] bytes = new byte[3 + utf8(text).length];
        bytes[0] = (byte) 0xEF;
        bytes[1] = (byte) 0xBB;
        bytes[2] = (byte) 0xBF;
        System.arraycopy(utf8(text), 0, bytes, 3, utf8(text).length);

        UploadReadResult result = UploadReader.read(bytes, null, null, null);

        assertThat(result.ok()).isTrue();
        assertThat(result.columns()).containsExactly(NAAM, PHONE_HI);
        assertThat(result.phoneColumn()).isEqualTo(1);
        assertThat(result.nameColumn()).isEqualTo(0);
        assertThat(result.rows().get(0).name()).isEqualTo(RAJESH);
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
    }

    @Test
    void notUtf8TextFallsBackToWindows1252() {
        // "José" with the é as the single byte 0xE9, which is not valid UTF-8 and is valid Windows-1252
        byte[] bytes = "Name,Mobile\nJosé,9876543210\n".getBytes(Charset.forName("windows-1252"));

        UploadReadResult result = UploadReader.read(bytes, null, null, null);

        assertThat(result.rows().get(0).name()).isEqualTo("José");
        assertThat(result.rows().get(0).state()).isEqualTo(UploadRow.State.READY);
    }

    @Test
    void utf16TabSeparatedExportWithBomIsRead() {
        byte[] text = "Name\tMobile\nAsha\t9876543210\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] bytes = new byte[2 + text.length];
        bytes[0] = (byte) 0xFF;
        bytes[1] = (byte) 0xFE;
        System.arraycopy(text, 0, bytes, 2, text.length);

        UploadReadResult result = UploadReader.read(bytes, null, null, null);

        assertThat(result.ok()).isTrue();
        assertThat(result.columns()).containsExactly("Name", "Mobile");
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
    }

    @Test
    void scientificTextThatLostDigitsIsRefusedAndTheFullOneIsKept() {
        UploadReadResult result = readCsv("Name,Mobile\nA,9.19876E+11\nB,9.19876543210E+11\n");

        assertThat(result.rows().get(0).state()).isEqualTo(UploadRow.State.INVALID);
        assertThat(result.rows().get(0).reason()).isEqualTo(UploadRow.Reason.SHORTENED_BY_SPREADSHEET);
        assertThat(result.rows().get(1).phone()).isEqualTo("+919876543210");
    }

    @Test
    void blankRowsAreSkippedAndDoNotCount() {
        UploadReadResult result = readCsv("Name,Mobile\n\n  ,\nAsha,9876543210\n,\n");

        assertThat(result.rows()).hasSize(1);
        assertThat(result.rows().get(0).rowNumber()).isEqualTo(4);
    }

    @Test
    void fiveThousandDataRowsAreAcceptedAndFiveThousandOneIsRefused() {
        StringBuilder five = new StringBuilder("Name,Mobile\n");
        for (int i = 0; i < UploadReader.MAX_DATA_ROWS; i++) {
            five.append("P").append(i).append(',').append("98").append(String.format("%08d", i)).append('\n');
        }
        UploadReadResult ok = readCsv(five.toString());
        assertThat(ok.ok()).isTrue();
        assertThat(ok.rows()).hasSize(UploadReader.MAX_DATA_ROWS);

        StringBuilder six = new StringBuilder(five).append("Extra,9876500000\n");
        assertThat(readCsv(six.toString()).error()).isEqualTo(UploadError.TOO_MANY_ROWS);
    }

    @Test
    void headerlessFileWithTooManyRowsIsRefused() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i <= UploadReader.MAX_DATA_ROWS; i++) {
            text.append("98").append(String.format("%08d", i)).append('\n');
        }
        assertThat(readCsv(text.toString()).error()).isEqualTo(UploadError.TOO_MANY_ROWS);
    }

    @Test
    void fiftyColumnsAreAcceptedAndFiftyOneRefused() {
        List<String> fifty = new ArrayList<>();
        for (int i = 0; i < UploadReader.MAX_COLUMNS; i++) {
            fifty.add("C" + i);
        }
        fifty.set(1, "Mobile");
        String header = String.join(",", fifty);
        assertThat(readCsv(header + "\nx,9876543210" + ",x".repeat(UploadReader.MAX_COLUMNS - 2) + "\n").ok()).isTrue();

        assertThat(readCsv(header + ",extra\nx,9876543210\n").error()).isEqualTo(UploadError.TOO_MANY_COLUMNS);
    }

    @Test
    void emptyFilesAreEmpty() {
        assertThat(UploadReader.read(new byte[0], null, null, null).error()).isEqualTo(UploadError.EMPTY);
        assertThat(readCsv("\n  \n\t\n").error()).isEqualTo(UploadError.EMPTY);
    }

    @Test
    void filesOverFiveMegabytesAreRefusedBeforeAnyParsing() {
        byte[] big = new byte[UploadReader.MAX_BYTES + 1];
        java.util.Arrays.fill(big, (byte) 'a');
        assertThat(UploadReader.read(big, null, null, null).error()).isEqualTo(UploadError.TOO_LARGE);
    }

    @Test
    void aProgramRenamedToCsvIsRefused() {
        byte[] exe = {'M', 'Z', (byte) 0x90, 0, 3, 0, 0, 0, 4, 0, 0, 0};

        assertThat(UploadReader.read(exe, null, null, null).error()).isEqualTo(UploadError.UNSUPPORTED_FORMAT);
    }

    @Test
    void anOpenDocumentSpreadsheetIsRefusedWithTheSameAdvice() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("mimetype"));
            zip.write("application/vnd.oasis.opendocument.spreadsheet".getBytes(StandardCharsets.US_ASCII));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("content.xml"));
            zip.write("<office:document-content/>".getBytes(StandardCharsets.US_ASCII));
            zip.closeEntry();
        }

        assertThat(UploadReader.read(out.toByteArray(), null, null, null).error()).isEqualTo(UploadError.UNSUPPORTED_FORMAT);
    }

    @Test
    void aZipBombIsRefusedWithoutExpandingIt() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("xl/workbook.xml"));
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 60; i++) {
                zip.write(zeros);
            }
            zip.closeEntry();
        }

        // About 60 MB of zeros in a few tens of kilobytes: POI's inflate-ratio guard refuses it
        assertThat(UploadReader.read(out.toByteArray(), null, null, null).error()).isEqualTo(UploadError.UNREADABLE);
    }

    // ---- Excel ----

    @Test
    void xlsxNumbersAreReadInFullAndTextPhonesToo() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        var sheet = wb.createSheet("Patients");
        sheet.createRow(0).createCell(0).setCellValue("Patient");
        sheet.getRow(0).createCell(1).setCellValue("Mobile");
        Row r1 = sheet.createRow(1);
        r1.createCell(0).setCellValue(RAJESH);
        r1.createCell(1).setCellValue(9876543210d);
        Row r2 = sheet.createRow(2);
        r2.createCell(0).setCellValue("Meena");
        r2.createCell(1).setCellValue("+91 98765 43211");
        sheet.createRow(3); // blank
        Row r4 = sheet.createRow(4);
        r4.createCell(0).setCellValue("Rounded");
        r4.createCell(1).setCellValue("9.19876E+11");

        UploadReadResult result = UploadReader.read(workbookBytes(wb), null, null, null);

        assertThat(result.ok()).isTrue();
        assertThat(result.format()).isEqualTo(UploadFormat.XLSX);
        assertThat(result.sheetNames()).containsExactly("Patients");
        assertThat(result.sheetName()).isEqualTo("Patients");
        assertThat(result.phoneColumn()).isEqualTo(1);
        assertThat(result.rows()).hasSize(3);
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
        assertThat(result.rows().get(0).rowNumber()).isEqualTo(2);
        assertThat(result.rows().get(0).name()).isEqualTo(RAJESH);
        assertThat(result.rows().get(1).phone()).isEqualTo("+919876543211");
        assertThat(result.rows().get(2).reason()).isEqualTo(UploadRow.Reason.SHORTENED_BY_SPREADSHEET);
    }

    @Test
    void hiddenSheetsAreSkippedAndTheRequestedVisibleSheetIsRead() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        wb.createSheet("Old").createRow(0).createCell(0).setCellValue("9876543210");
        wb.setSheetVisibility(0, SheetVisibility.HIDDEN);
        wb.createSheet("Patients").createRow(0).createCell(0).setCellValue("9876543211");
        wb.createSheet("Camp").createRow(0).createCell(0).setCellValue("9876543212");
        byte[] bytes = workbookBytes(wb);

        UploadReadResult first = UploadReader.read(bytes, null, null, null);
        assertThat(first.sheetNames()).containsExactly("Patients", "Camp");
        assertThat(first.sheetName()).isEqualTo("Patients");
        assertThat(first.rows().get(0).phone()).isEqualTo("+919876543211");

        UploadReadResult camp = UploadReader.read(bytes, "Camp", null, null);
        assertThat(camp.sheetName()).isEqualTo("Camp");
        assertThat(camp.rows().get(0).phone()).isEqualTo("+919876543212");
    }

    @Test
    void formulaValueSavedByExcelIsReadAsItsResult() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        var sheet = wb.createSheet("Sheet1");
        sheet.createRow(0).createCell(0).setCellValue("Mobile");
        Row row = sheet.createRow(1);
        row.createCell(0).setCellValue(9876543210d);
        row.createCell(1).setCellFormula("A2");
        sheet.getRow(0).createCell(1).setCellValue("Copy");
        wb.getCreationHelper().createFormulaEvaluator().evaluateAll();

        UploadReadResult result = UploadReader.read(workbookBytes(wb), null, 1, null);

        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
    }

    @Test
    void oldExcelBinaryFormatIsRead() throws Exception {
        HSSFWorkbook wb = new HSSFWorkbook();
        var sheet = wb.createSheet("Sheet1");
        sheet.createRow(0).createCell(0).setCellValue("Name");
        sheet.getRow(0).createCell(1).setCellValue("Mobile");
        sheet.createRow(1).createCell(0).setCellValue("Asha");
        sheet.getRow(1).createCell(1).setCellValue(9876543210d);

        UploadReadResult result = UploadReader.read(workbookBytes(wb), null, null, null);

        assertThat(result.format()).isEqualTo(UploadFormat.XLS);
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543210");
        assertThat(result.rows().get(0).name()).isEqualTo("Asha");
    }

    @Test
    void aPasswordProtectedWorkbookIsRefusedAndNotOpened() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        wb.createSheet("Sheet1").createRow(0).createCell(0).setCellValue("9876543210");
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        wb.write(plain);
        wb.close();

        POIFSFileSystem fs = new POIFSFileSystem();
        EncryptionInfo info = new EncryptionInfo(EncryptionMode.agile);
        Encryptor encryptor = info.getEncryptor();
        encryptor.confirmPassword("not-a-real-password");
        try (OutputStream os = encryptor.getDataStream(fs.getRoot())) {
            os.write(plain.toByteArray());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        fs.writeFilesystem(out);
        fs.close();

        assertThat(UploadReader.read(out.toByteArray(), null, null, null).error()).isEqualTo(UploadError.PASSWORD_PROTECTED);
    }

    @Test
    void aWorkbookWithOnlyHiddenSheetsIsRefused() throws Exception {
        XSSFWorkbook wb = new XSSFWorkbook();
        wb.createSheet("A").createRow(0).createCell(0).setCellValue("9876543210");
        wb.setSheetVisibility(0, SheetVisibility.HIDDEN);

        assertThat(UploadReader.read(workbookBytes(wb), null, null, null).error()).isEqualTo(UploadError.NO_VISIBLE_SHEET);
    }

    @Test
    void reDerivingStoredCellsGivesWhatAFreshReadWithTheSameColumnsGives() {
        String csv = "Name,Mobile,Alt\nAsha,12345,9876543210\nRavi,9876543211,9876543212\nAsha again,9876543210,\n";
        UploadReadResult first = readCsv(csv);
        assertThat(first.phoneColumn()).isEqualTo(1);

        for (Integer phone : new Integer[] {null, 1, 2}) {
            for (Integer name : new Integer[] {null, 0}) {
                UploadReadResult fresh = UploadReader.read(utf8(csv), null, phone, name);
                UploadReadResult again = UploadReader.rederive(first.columns(), first.hasHeader(), first.rows(), phone, name);

                assertThat(again.phoneColumn()).as("phone %s", phone).isEqualTo(fresh.phoneColumn());
                assertThat(again.nameColumn()).as("name %s", name).isEqualTo(fresh.nameColumn());
                assertThat(again.rows()).as("phone %s, name %s", phone, name).isEqualTo(fresh.rows());
            }
        }
    }

    @Test
    void reDerivingWithAnotherPhoneColumnChangesTheStatesOnly() {
        UploadReadResult first = readCsv("Name,Mobile,Alt\nAsha,12345,9876543210\nRavi,9876543211,9876543212\n");
        UploadReadResult moved = UploadReader.rederive(first.columns(), first.hasHeader(), first.rows(), 2, null);

        assertThat(moved.count(UploadRow.State.READY)).isEqualTo(2);
        assertThat(moved.rows().get(0).phone()).isEqualTo("+919876543210");
        assertThat(moved.rows().get(0).rowNumber()).isEqualTo(2);
    }

    @Test
    void columnChosenByTheUserWins() {
        UploadReadResult result = UploadReader.read(utf8("Name,Mobile,Alt\nAsha,9876543210,9876543211\n"), null, 2, 0);

        assertThat(result.phoneColumn()).isEqualTo(2);
        assertThat(result.rows().get(0).phone()).isEqualTo("+919876543211");
    }
}
