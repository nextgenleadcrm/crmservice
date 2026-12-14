package com.kvs.crm.campaign.upload;

import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType;
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a phone cell from a spreadsheet or CSV into E.164 (plan 26, phase 1). Rules: spreadsheets mangle numbers, so the
 * reader is forgiving about spacing and prefixes, then strict about validity (libphonenumber, a mobile number).
 * A 10-digit number is read as Indian (+91), the tenant default for now.
 */
public final class PhoneNumbers {

    /** Why a cell is not a usable number */
    public enum Problem {
        EMPTY,
        /** Excel showed the number in scientific form and saved fewer digits than the number had (9.19876E+11) */
        SHORTENED_BY_SPREADSHEET,
        NOT_A_PHONE
    }

    /** Either a valid E.164 number (`+919876543210`) or the problem */
    public record Result(String e164, Problem problem) {

        public boolean valid() {
            return e164 != null;
        }

        /** The digits only, as {@code contacts.phone_normalized} stores them (no plus sign) */
        public String digits() {
            return e164 == null ? null : e164.substring(1);
        }
    }

    private static final String DEFAULT_CALLING_CODE = "91";

    /** Excel's scientific form as text: 9.19876E+11, 9E11, 9.5e+1 */
    private static final Pattern SCIENTIFIC = Pattern.compile("^\\+?(\\d)(?:\\.(\\d+))?E\\+?(\\d+)$", Pattern.CASE_INSENSITIVE);
    /** Spaces, dashes, dots and brackets people type between digits (no-break space too) */
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\-.()\\[\\]/\\u00A0]");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern LOOKS_LIKE_PHONE = Pattern.compile("\\+?\\d{7,15}");

    private PhoneNumbers() {}

    /** Whether a cell looks like a phone number at all (used to tell a header row from a data row) */
    public static boolean looksLikePhone(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.replace("​", "").trim();
        if (s.startsWith("'")) {
            s = s.substring(1).trim();
        }
        if (SCIENTIFIC.matcher(s).matches()) {
            return true;
        }
        return LOOKS_LIKE_PHONE.matcher(SEPARATORS.matcher(s).replaceAll("")).matches();
    }

    public static Result normalize(String raw) {
        if (raw == null) {
            return new Result(null, Problem.EMPTY);
        }
        String s = raw.replace("​", "").trim();
        if (s.startsWith("'")) {
            // A leading apostrophe forces text in Excel; it is not part of the number
            s = s.substring(1).trim();
        }
        if (s.isEmpty()) {
            return new Result(null, Problem.EMPTY);
        }

        Matcher sci = SCIENTIFIC.matcher(s);
        if (sci.matches()) {
            String mantissa = sci.group(1) + (sci.group(2) == null ? "" : sci.group(2));
            int exponent;
            try {
                exponent = Integer.parseInt(sci.group(3));
            } catch (NumberFormatException e) {
                return new Result(null, Problem.NOT_A_PHONE);
            }
            // Digits after the mantissa are zeros the format invented. If the exponent is larger than the mantissa's
            // own digits, the cell was rounded: the real number cannot be recovered, so it is refused, not guessed.
            if (exponent > mantissa.length() - 1) {
                return new Result(null, Problem.SHORTENED_BY_SPREADSHEET);
            }
            if (exponent < mantissa.length() - 1) {
                return new Result(null, Problem.NOT_A_PHONE);
            }
            s = mantissa;
        }

        boolean plus = s.startsWith("+");
        String body = SEPARATORS.matcher(plus ? s.substring(1) : s).replaceAll("");
        if (!DIGITS.matcher(body).matches()) {
            return new Result(null, Problem.NOT_A_PHONE);
        }
        if (!plus && body.startsWith("00")) {
            // International prefix 00 means +
            body = body.substring(2);
            plus = true;
        }
        body = stripLeadingZeros(body);
        if (body.isEmpty()) {
            return new Result(null, Problem.NOT_A_PHONE);
        }

        String candidate;
        if (plus) {
            candidate = "+" + body;
        } else if (body.length() == 10 && "6789".indexOf(body.charAt(0)) >= 0) {
            candidate = "+" + DEFAULT_CALLING_CODE + body;
        } else if (body.length() == 12 && body.startsWith(DEFAULT_CALLING_CODE)) {
            candidate = "+" + body;
        } else if (body.length() >= 11 && body.length() <= 15) {
            candidate = "+" + body;
        } else {
            return new Result(null, Problem.NOT_A_PHONE);
        }

        try {
            PhoneNumberUtil util = PhoneNumberUtil.getInstance();
            PhoneNumber number = util.parse(candidate, null);
            if (!util.isValidNumber(number)) {
                return new Result(null, Problem.NOT_A_PHONE);
            }
            PhoneNumberType type = util.getNumberType(number);
            if (type != PhoneNumberType.MOBILE && type != PhoneNumberType.FIXED_LINE_OR_MOBILE) {
                return new Result(null, Problem.NOT_A_PHONE);
            }
            return new Result(util.format(number, PhoneNumberFormat.E164), null);
        } catch (NumberParseException e) {
            return new Result(null, Problem.NOT_A_PHONE);
        }
    }

    private static String stripLeadingZeros(String digits) {
        int i = 0;
        while (i < digits.length() && digits.charAt(i) == '0') {
            i++;
        }
        return digits.substring(i);
    }
}
