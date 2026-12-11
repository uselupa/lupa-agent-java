package dev.lupa.agent;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps secrets out of captured output. A value is replaced by {@code ***} when the variable or
 * field holding it has a sensitive name, and text is scrubbed of anything shaped like a payment
 * card number, a JSON web token, a bearer credential, an e-mail address or a phone number,
 * whatever the variable is called. Names alone are not enough: a login form's e-mail often
 * travels in a variable called {@code key} or {@code value}.
 *
 * <p>Masking is on by default and cannot be switched off; more names can be added when the agent starts.
 * An added name is matched word by word: {@code phone} also hides {@code clientPhone},
 * {@code phone_number} and {@code emailOrPhone}, but not {@code telephoneBook} written as one word,
 * and {@code ip} hides {@code clientIp} but not {@code zip}.
 */
final class Masking {

    static final String MASK = "***";

    /** A name is sensitive when, lower-cased and without separators, it contains one of these. */
    private static final String[] FRAGMENTS = {
        "password", "passwd", "passphrase", "pwd", "secret", "token", "apikey", "authorization",
        "credential", "privatekey", "cardnumber", "cvv", "cvc", "ssn", "cookie", "sessionid", "sessionkey"
    };
    /** Short names that are sensitive only as the whole name ("pin" must not match "shipping"). */
    private static final Set<String> WHOLE_NAMES = Set.of("pin", "pan", "auth", "otp");
    private static final Set<String> EXTRA_NAMES = ConcurrentHashMap.newKeySet(); // each entry: words joined by a space
    private static final Set<String> SHOWN_NAMES = ConcurrentHashMap.newKeySet(); // empty: show everything not masked
    private static final Pattern WORD_BREAK =
            Pattern.compile("[_\\-$\\s]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    private static final Pattern CARD = Pattern.compile("(?<![\\d.])\\d(?:[ -]?\\d){14,18}(?![\\d.])");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}");
    /** Inside text, only numbers written internationally (+994 50 ...) are taken for phone numbers. */
    private static final Pattern PHONE_IN_TEXT = Pattern.compile("\\+\\d(?:[ ()-]{0,2}\\d){7,14}");
    /** A value that is nothing but 9 to 15 digits with phone punctuation is taken for one, with or without a plus. */
    private static final Pattern PHONE_ALONE = Pattern.compile("\\+?\\(?\\d(?:[ ()-]{0,2}\\d){8,14}");
    private static volatile boolean personal = true;
    /** The name and password inside an address such as postgres://name:password@host. */
    private static final Pattern URL_LOGIN = Pattern.compile("(?<=://)[^/\\s:@]+:[^@\\s/]+(?=@)");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private Masking() {
    }

    static void addNames(Collection<String> names) {
        for (String name : names) {
            String words = words(name);
            if (!words.isEmpty()) {
                EXTRA_NAMES.add(words);
            }
        }
    }

    /**
     * Turns on "show only these": once any name is given, a variable or field is shown only if its
     * name contains one of them as a word. Everything else is masked, whatever it is called.
     */
    static void showOnly(Collection<String> names) {
        for (String name : names) {
            String words = words(name);
            if (!words.isEmpty()) {
                SHOWN_NAMES.add(words);
            }
        }
    }

    /** Back to the built-in rules alone. For tests, which share one JVM. */
    static void reset() {
        EXTRA_NAMES.clear();
        SHOWN_NAMES.clear();
        personal = true;
    }

    static int shownNames() {
        return SHOWN_NAMES.size();
    }

    /** True if a value with this name must not be shown: it is sensitive, or it is not on the "show only" list. */
    static boolean hidden(String name) {
        if (sensitive(name)) {
            return true;
        }
        if (SHOWN_NAMES.isEmpty() || "this".equals(name)) {
            return false;
        }
        String words = ' ' + words(name) + ' ';
        for (String shown : SHOWN_NAMES) {
            if (words.contains(' ' + shown + ' ')) {
                return false;
            }
        }
        return true;
    }

    /** E-mail addresses and phone numbers are scrubbed by shape unless this is switched off with {@code pii=show}. */
    static void scrubPersonal(boolean on) {
        personal = on;
    }

    static int extraNames() {
        return EXTRA_NAMES.size();
    }

    private static final java.util.regex.Pattern JSON_STRING = java.util.regex.Pattern.compile("\"([^\"\\\\]{1,60})\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final java.util.regex.Pattern JSON_NUMBER = java.util.regex.Pattern.compile("\"([^\"\\\\]{1,60})\"\\s*:\\s*(-?[0-9][0-9.eE+-]*)");
    private static final java.util.regex.Pattern FORM_PAIR = java.util.regex.Pattern.compile("(^|&)([^=&]{1,60})=([^&]*)");
    private static final java.util.regex.Pattern XML_TAG = java.util.regex.Pattern.compile("<([A-Za-z_][\\w.-]{0,59})>([^<]*)</\\1>");

    /** Names whose values in a request or response body are hidden, besides everything {@link #sensitive} hides. */
    private static boolean bodySensitive(String name) {
        if (sensitive(name)) {
            return true;
        }
        String words = ' ' + words(name) + ' ';
        for (String word : new String[] {"email", "mail", "phone", "mobile", "card", "cvv", "cvc", "iban", "ssn", "pan", "birth", "dob", "address", "passport"}) {
            if (words.contains(' ' + word + ' ')) {
                return true;
            }
        }
        return false;
    }

    /** A body (JSON, form or XML) with the values of sensitive names replaced by the mask, then the same shape scrubbing as any text. */
    static String scrubBody(String body, String contentType) {
        String text = body;
        java.util.regex.Matcher json = JSON_STRING.matcher(text);
        StringBuilder out = new StringBuilder();
        while (json.find()) {
            json.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(bodySensitive(json.group(1)) ? '"' + json.group(1) + "\":\"" + MASK + '"' : json.group()));
        }
        json.appendTail(out);
        text = out.toString();
        java.util.regex.Matcher number = JSON_NUMBER.matcher(text);
        out = new StringBuilder();
        while (number.find()) {
            number.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(bodySensitive(number.group(1)) ? '"' + number.group(1) + "\":\"" + MASK + '"' : number.group()));
        }
        number.appendTail(out);
        text = out.toString();
        String lower = contentType == null ? "" : contentType.toLowerCase();
        if (lower.contains("x-www-form-urlencoded")) {
            java.util.regex.Matcher form = FORM_PAIR.matcher(text);
            out = new StringBuilder();
            while (form.find()) {
                form.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(form.group(1) + form.group(2) + '=' + (bodySensitive(form.group(2)) ? MASK : form.group(3))));
            }
            form.appendTail(out);
            text = out.toString();
        } else if (lower.contains("xml")) {
            java.util.regex.Matcher xml = XML_TAG.matcher(text);
            out = new StringBuilder();
            while (xml.find()) {
                xml.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(bodySensitive(xml.group(1)) ? '<' + xml.group(1) + '>' + MASK + "</" + xml.group(1) + '>' : xml.group()));
            }
            xml.appendTail(out);
            text = out.toString();
        }
        return scrub(personal(text));
    }

    private static final java.util.regex.Pattern IBAN = java.util.regex.Pattern.compile("\\b[A-Z]{2}[0-9]{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,4})?\\b");
    private static final java.util.regex.Pattern PHONE = java.util.regex.Pattern.compile("(?<![\\w.])\\+?[0-9][0-9 ()./-]{7,17}[0-9](?![\\w])");

    /** Personal data that sits inside text values, whatever the field is called: addresses, phone numbers, IBANs, tokens. */
    static String personal(String text) {
        String hidden = IBAN.matcher(EMAIL.matcher(text).replaceAll(MASK)).replaceAll(MASK);
        return PHONE.matcher(hidden).replaceAll(MASK);
    }

    /** True if a variable or field with this name must not be shown. */
    static boolean sensitive(String name) {
        String normalized = normalize(name);
        if (WHOLE_NAMES.contains(normalized)) {
            return true;
        }
        if (!EXTRA_NAMES.isEmpty()) {
            String words = ' ' + words(name) + ' ';
            for (String extra : EXTRA_NAMES) {
                if (words.contains(' ' + extra + ' ')) {
                    return true;
                }
            }
        }
        for (String fragment : FRAGMENTS) {
            if (normalized.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    /** Replaces card numbers, web tokens and bearer credentials inside a piece of text. */
    static String scrub(String text) {
        if (text.length() < 6) {
            return text;
        }
        if (personal && PHONE_ALONE.matcher(text.trim()).matches()) {
            return MASK;
        }
        String result = URL_LOGIN.matcher(JWT.matcher(text).replaceAll(MASK)).replaceAll(Matcher.quoteReplacement(MASK));
        if (personal) {
            result = EMAIL.matcher(result).replaceAll(MASK);
            result = PHONE_IN_TEXT.matcher(result).replaceAll(MASK);
        }
        result = BEARER.matcher(result).replaceAll("$1 " + MASK);
        Matcher cards = CARD.matcher(result);
        StringBuilder out = null;
        while (cards.find()) {
            if (luhn(cards.group())) {
                if (out == null) {
                    out = new StringBuilder();
                }
                cards.appendReplacement(out, Matcher.quoteReplacement(MASK));
            }
        }
        if (out == null) {
            return result;
        }
        cards.appendTail(out);
        return out.toString();
    }

    /** The checksum every real payment card number satisfies; it rules out most other digit runs. */
    private static boolean luhn(String candidate) {
        int sum = 0;
        boolean doubled = false;
        for (int i = candidate.length() - 1; i >= 0; i--) {
            char c = candidate.charAt(i);
            if (c < '0' || c > '9') {
                continue;
            }
            int digit = c - '0';
            if (doubled) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubled = !doubled;
        }
        return sum % 10 == 0;
    }

    /** "clientPhone", "client_phone" and "ClientPHONE" all become "client phone". */
    private static String words(String name) {
        StringBuilder out = new StringBuilder();
        for (String word : WORD_BREAK.split(name.trim())) {
            if (!word.isEmpty()) {
                out.append(out.length() > 0 ? " " : "").append(word.toLowerCase(Locale.ROOT));
            }
        }
        return out.toString();
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace("$", "").trim();
    }
}
