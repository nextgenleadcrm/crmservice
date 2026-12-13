package com.kvs.crm.campaign.upload;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.poifs.filesystem.DirectoryEntry;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;

/**
 * Decides what a file really is from its bytes, never from its name (plan 26). Also turns CSV bytes into text.
 */
final class UploadSniffer {

    private static final int[] ZIP_MAGIC = {0x50, 0x4B, 0x03, 0x04};
    private static final int[] OLE_MAGIC = {0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1};
    private static final int SNIFF_BYTES = 8192;
    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    private UploadSniffer() {}

    static UploadFormat detect(byte[] bytes) {
        if (bytes.length == 0) {
            throw new UploadRefused(UploadError.EMPTY);
        }
        if (bytes.length > UploadReader.MAX_BYTES) {
            throw new UploadRefused(UploadError.TOO_LARGE);
        }
        if (startsWith(bytes, ZIP_MAGIC)) {
            // .xlsx has xl/workbook.xml. .ods, .docx and any other zip do not, and are refused
            if (hasZipEntry(bytes, "xl/workbook.xml")) {
                return UploadFormat.XLSX;
            }
            throw new UploadRefused(UploadError.UNSUPPORTED_FORMAT);
        }
        if (startsWith(bytes, OLE_MAGIC)) {
            return oleFormat(bytes);
        }
        if (!looksLikeText(bytes)) {
            throw new UploadRefused(UploadError.UNSUPPORTED_FORMAT);
        }
        return UploadFormat.CSV;
    }

    /** The text of a CSV file: BOM first, then UTF-8 if it is valid, else Windows-1252 (what Excel saves as "CSV") */
    static String decodeText(byte[] bytes) {
        if (startsWith(bytes, new int[] {0xFF, 0xFE})) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (startsWith(bytes, new int[] {0xFE, 0xFF})) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        int offset = startsWith(bytes, new int[] {0xEF, 0xBB, 0xBF}) ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, offset, bytes.length - offset, WINDOWS_1252);
        }
    }

    /** The separator used by most of the first lines: comma, semicolon or tab (Excel's "Unicode text" export) */
    static char delimiter(String text) {
        List<String> sample = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            if (!line.isBlank()) {
                sample.add(line);
                if (sample.size() == 5) {
                    break;
                }
            }
        }
        char best = ',';
        int bestCount = -1;
        for (char candidate : new char[] {',', ';', '\t'}) {
            int count = 0;
            for (String line : sample) {
                count += (int) line.chars().filter(c -> c == candidate).count();
            }
            if (count > bestCount) {
                best = candidate;
                bestCount = count;
            }
        }
        return best;
    }

    private static UploadFormat oleFormat(byte[] bytes) {
        POIFSFileSystem fs;
        try {
            fs = new POIFSFileSystem(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
        try (fs) {
            DirectoryEntry root = fs.getRoot();
            if (root.hasEntry("EncryptedPackage")) {
                throw new UploadRefused(UploadError.PASSWORD_PROTECTED);
            }
            if (root.hasEntry("Workbook") || root.hasEntry("Book")) {
                return UploadFormat.XLS;
            }
            throw new UploadRefused(UploadError.UNSUPPORTED_FORMAT);
        } catch (IOException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
    }

    private static boolean hasZipEntry(byte[] bytes, String name) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (name.equals(entry.getName())) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            throw new UploadRefused(UploadError.UNREADABLE);
        }
    }

    /** Text if the first bytes have no NUL and no control characters other than tab and line breaks (a .exe fails) */
    private static boolean looksLikeText(byte[] bytes) {
        if (startsWith(bytes, new int[] {0xFF, 0xFE}) || startsWith(bytes, new int[] {0xFE, 0xFF})) {
            return true;
        }
        int end = Math.min(bytes.length, SNIFF_BYTES);
        for (int i = 0; i < end; i++) {
            int value = bytes[i] & 0xFF;
            if (value == 0 || value == 0x7F) {
                return false;
            }
            if (value < 0x20 && value != '\t' && value != '\n' && value != '\r') {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWith(byte[] bytes, int[] magic) {
        if (bytes.length < magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if ((bytes[i] & 0xFF) != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
