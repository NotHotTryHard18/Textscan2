package io.github.phototext;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conservative OCR postprocessor for mixed Russian and Latin text.
 *
 * Never blindly changes I to 1 or O to 0: Latin text and Roman numerals
 * are retained. English-only OCR can help distinguish short technical
 * tokens inside otherwise Cyrillic sentences. Ordinary Russian prose is
 * always taken from the Russian+English model, not transliterated.
 *
 * This class is free of Android dependencies for repeatable JVM tests.
 */
public final class MixedScriptOcr {
    private static final Pattern TOKEN = Pattern.compile("\\S+");
    private static final Pattern SCIENTIFIC_CODE =
            Pattern.compile("[A-Za-z][A-Za-z0-9/_+\\-]{1,14}");
    private static final Pattern NUMERIC =
            Pattern.compile("[0-9OоОIl|]{2,}(?:[.,][0-9OоОIl|]+)?");
    private static final Pattern FORMULA =
            Pattern.compile("[A-Za-zА-Яа-я0-9]+(?:[-+/][A-Za-zА-Яа-я0-9]+)*");

    private MixedScriptOcr() {}

    public static boolean mayContainAmbiguity(String text) {
        if (text == null || text.isEmpty()) return false;
        for (String word : text.split("\\s+")) {
            String core = stripOuterPunctuation(word);
            if (core.length() <= 1) continue;
            if (containsDigit(core) || hasMixedScripts(core) || looksLikeUppercaseCode(core)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Merge two OCR reads of the SAME line or region. The English read is
     * only used for tokens that could plausibly be a Latin formula, receptor,
     * laboratory marker or mixed alphanumeric number. Everything else stays
     * exactly as recognized by the Russian+English model.
     */
    public static String refine(String primary, String english) {
        if (primary == null) return "";
        if (primary.trim().isEmpty()) return primary;
        String[] secondary = tokens(english);
        int count = countTokens(primary);
        boolean aligned = secondary.length == count;
        Matcher parts = TOKEN.matcher(primary);
        StringBuilder result = new StringBuilder();
        int end = 0, index = 0;
        String previous = "";
        while (parts.find()) {
            String current = parts.group();
            result.append(primary, end, parts.start());
            String alt = aligned ? secondary[index] : "";
            result.append(refineToken(current, alt, previous));
            previous = current;
            index++;
            end = parts.end();
        }
        result.append(primary, end, primary.length());
        return result.toString();
    }

    static String refineToken(String original, String candidate, String previous) {
        if (original == null || original.isEmpty()) return original;
        int first = 0, last = original.length();
        while (first < last && !isCodeGlyph(original.charAt(first))) first++;
        while (last > first && !isCodeGlyph(original.charAt(last - 1))) last--;
        if (last <= first) return original;

        String core = original.substring(first, last);
        String replacement = correctNumberShape(core);
        String alternative = stripOuterPunctuation(candidate);

        // If one model sees "lO1" and the independent model sees "101",
        // trust the digit-only read ONLY for a multi-digit number. Never
        // rewrite short chemical symbols such as O2 or codes like IL1.
        if (core.length() >= 3
                && core.matches("[0-9OоОIl|]{3,}")
                && alternative.matches("[0-9]{3,}")
                && core.length() == alternative.length()
                && containsDigit(core)) {
            replacement = alternative;
        }

        // Do not replace words in Cyrillic prose with Latin transliteration.
        // Verify that the source is already code-like (short, uppercase, or
        // alphanumeric), and the English model produced a plausible code.
        if (alternative.length() >= 2
                && alternative.length() <= 15
                && SCIENTIFIC_CODE.matcher(alternative).matches()
                && looksLikeCodeSource(core)
                && (looksLikeCodeContext(previous) || containsDigit(core)
                        || hasMixedScripts(core) || containsDigit(alternative))) {
            String englishCode = normalizeLatinCode(alternative);
            if (likelySameGlyphCount(core, englishCode)
                    && codeLooksPlausible(englishCode)
                    && isSaferAlternative(replacement, englishCode, previous)) {
                replacement = englishCode;
            }
        }
        replacement = correctNumberShape(replacement);
        return original.substring(0, first) + replacement + original.substring(last);
    }

    private static boolean isSaferAlternative(String base, String alt, String previous) {
        if (base.equals(alt)) return false;
        if (base.matches("\\d+(?:[.,]\\d+)?")) return false;
        // An alternate OCR result must not turn an ALREADY correctly read
        // numeric slot into a letter: H1N1 must not become HIN1.
        int baseDigits = digitCount(base), altDigits = digitCount(alt);
        boolean initialCodeRepair = base.length() >= 2 && alt.length() >= 2
                && Character.isDigit(base.charAt(0))
                && Character.isLetter(base.charAt(1))
                && Character.isLetter(alt.charAt(0))
                && altDigits >= 1;
        if (altDigits < baseDigits && !initialCodeRepair) return false;
        // Never replace normal Russian abbreviations without both strong
        // visual similarity and a scientific-code context.
        if (allCyrillic(base)) {
            if (alt.length() >= 3 && hasNumeralLikePattern(alt)) return true;
            if (!looksLikeCodeContext(previous) || !alt.matches("[A-Z]{2,6}")
                    || !base.matches("[А-ЯЁ]{2,6}")) return false;
            String shape = normalizeLatinCode(base);
            if (!shape.matches("[A-Z]{2,6}")
                    || shape.length() != alt.length()) return false;
            int changes = 0;
            for (int i = 0; i < shape.length(); i++)
                if (shape.charAt(i) != alt.charAt(i)) changes++;
            return changes <= 1;
        }
        // Avoid converting any preexisting mathematical expression 11-1 to IL-1.
        if (base.matches("\\d+[+\\-/]\\d+")) return false;
        int latin = 0;
        for (int i = 0; i < base.length(); i++)
            if (isLatin(base.charAt(i))) latin++;
        return latin > 0 || containsDigit(base) || hasMixedScripts(base);
    }

    private static boolean likelySameGlyphCount(String base, String alt) {
        // Latin/Russian OCR may disagree about punctuation, but a word with
        // twice as many characters is not a trustworthy replacement.
        return Math.abs(base.length() - alt.length()) <= 1;
    }

    private static boolean codeLooksPlausible(String value) {
        if (!SCIENTIFIC_CODE.matcher(value).matches()) return false;
        if (!looksLikeUppercaseCode(value)) return false;
        return containsDigit(value) || hasTwoUppercase(value);
    }

    private static boolean hasNumeralLikePattern(String value) {
        return containsDigit(value) && looksLikeUppercaseCode(value);
    }

    private static String normalizeLatinCode(String code) {
        // Visual homoglyphs only inside an ALREADY Latin/number formula.
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            switch (c) {
                case 'А': result.append('A'); break;
                case 'В': result.append('B'); break;
                case 'С': result.append('C'); break;
                case 'Е': result.append('E'); break;
                case 'Н': result.append('H'); break;
                case 'К': result.append('K'); break;
                case 'М': result.append('M'); break;
                case 'О': result.append('O'); break;
                case 'Р': result.append('P'); break;
                case 'Т': result.append('T'); break;
                case 'Х': result.append('X'); break;
                case 'а': result.append('a'); break;
                case 'е': result.append('e'); break;
                case 'о': result.append('o'); break;
                case 'р': result.append('p'); break;
                case 'с': result.append('c'); break;
                case 'х': result.append('x'); break;
                default: result.append(c);
            }
        }
        return result.toString();
    }

    /**
     * Change OCR 1/I/l and O/0 only in numeric runs having TWO or more
     * actual digits, or next to a decimal separator with a real digit.
     * This deliberately leaves I, II, IL-1, O2, CD4, IgG untouched.
     */
    private static String correctNumberShape(String token) {
        if (token.length() < 2 || token.length() > 20) return token;
        if (token.matches("[Il|][.,]\\d+")) {
            return "1" + token.substring(1);
        }
        if (!NUMERIC.matcher(token).matches()) return token;
        int digits = 0;
        for (int i = 0; i < token.length(); i++) {
            if (Character.isDigit(token.charAt(i))) digits++;
        }
        if (digits < 2) return token;
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c == 'O' || c == 'о' || c == 'О') result.append('0');
            else if (c == 'I' || c == 'l' || c == '|') result.append('1');
            else result.append(c);
        }
        return result.toString();
    }

    private static boolean looksLikeCodeSource(String core) {
        if (core.length() < 2 || core.length() > 15) return false;
        if (!FORMULA.matcher(core).matches()) return false;
        if (containsDigit(core) || hasMixedScripts(core)) return true;
        return looksLikeUppercaseCode(core);
    }

    private static boolean looksLikeCodeContext(String previous) {
        // Context is only supportive: unknown formulas are still recognized
        // from their shapes, rather than hardcoding a list of quiz answers.
        String p = previous.toLowerCase(Locale.ROOT).replaceAll("\\p{Punct}", "");
        return p.startsWith("образован") || p.startsWith("синтез")
                || p.startsWith("рецептор") || p.startsWith("содержан")
                || p.startsWith("концентрац") || p.startsWith("марк")
                || p.startsWith("активн") || p.startsWith("уровн");
    }

    private static boolean looksLikeUppercaseCode(String core) {
        int upper = 0, lower = 0;
        for (int i = 0; i < core.length(); i++) {
            char c = core.charAt(i);
            if (Character.isUpperCase(c)) upper++;
            if (Character.isLowerCase(c)) lower++;
        }
        return upper >= 1 && upper >= lower;
    }

    private static boolean hasTwoUppercase(String core) {
        int upper = 0;
        for (int i = 0; i < core.length(); i++)
            if (Character.isUpperCase(core.charAt(i))) upper++;
        return upper >= 2;
    }

    private static int digitCount(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++)
            if (Character.isDigit(text.charAt(i))) count++;
        return count;
    }

    private static boolean containsDigit(String text) {
        for (int i = 0; i < text.length(); i++)
            if (Character.isDigit(text.charAt(i))) return true;
        return false;
    }

    private static boolean hasMixedScripts(String text) {
        boolean latin = false, cyr = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isLatin(c)) latin = true;
            if (isCyrillic(c)) cyr = true;
        }
        return latin && cyr;
    }

    private static boolean allCyrillic(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) continue;
            if (!isCyrillic(c)) return false;
            count++;
        }
        return count > 0;
    }

    private static boolean isLatin(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
    private static boolean isCyrillic(char c) {
        return (c >= '\u0400' && c <= '\u052F');
    }
    private static boolean isCodeGlyph(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '+' || c == '/' || c == '|' || c == '.';
    }
    private static String stripOuterPunctuation(String value) {
        if (value == null) return "";
        int start = 0, end = value.length();
        while (start < end && !isCodeGlyph(value.charAt(start))) start++;
        while (end > start && !isCodeGlyph(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }
    private static int countTokens(String s) {
        Matcher match = TOKEN.matcher(s);
        int count = 0;
        while (match.find()) count++;
        return count;
    }
    private static String[] tokens(String s) {
        if (s == null || s.trim().isEmpty()) return new String[0];
        return s.trim().split("\\s+");
    }
}
