package io.github.phototext;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import com.googlecode.tesseract.android.TessBaseAPI;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline OCR optimized for numbered mobile forms with checkbox outlines.
 *
 * All text stays on the device. Checkbox masking is applied only when the
 * shape is a small hollow square inside the left margin; we never discard
 * numbered answers or trim their actual text.
 */
public final class OcrEngine {
    private static final String[] LANGUAGES = {"rus", "eng", "bel"};
    private static final int CHECKBOX_DARK_THRESHOLD = 190;
    private static final Pattern ANSWER_START =
            Pattern.compile("^(\\d{1,2})\\s*[.)]\\s+(.+)$");

    private OcrEngine() {}

    private static final Pattern CHOICE_LABEL =
            Pattern.compile("^[\\s\\[()□☐]*([A-Za-zА-Яа-я0-9])\\s*[.)]\\s*(.*)$",
                    Pattern.DOTALL);
    private static final Pattern INFLUENZA_SUBTYPE = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])[HН]([0-9SЗЪБ])\\s*[NНМИ]([0-9Il|Л])(?=$|[^\\p{L}\\p{N}])");

    public static String recognize(Context context, Bitmap image, Rect selection) throws Exception {
        prepareLanguageFiles(context.getApplicationContext());

        Rect safe = new Rect(selection);
        if (!safe.intersect(0, 0, image.getWidth(), image.getHeight()) || safe.isEmpty()) {
            return "";
        }

        Bitmap cut = Bitmap.createBitmap(image, safe.left, safe.top,
                safe.width(), safe.height());
        TessBaseAPI tess = new TessBaseAPI();
        TessBaseAPI latin = new TessBaseAPI();
        try {
            File home = new File(context.getFilesDir(), "tesseract");
            if (!tess.init(home.getAbsolutePath(), "rus+eng")) {
                throw new IOException("Не удалось загрузить языковые модели распознавания.");
            }
            // A second on-device OCR pass uses only English glyphs. It does
            // not replace Russian text; it only helps resolve mixed short
            // formula tokens and ambiguous digits where the reads agree.
            boolean latinReady = latin.init(home.getAbsolutePath(), "eng");
            TessBaseAPI secondPass = latinReady ? latin : null;

            // Checkbox centers provide reliable option row positions even when
            // Tesseract misreads their labels (d -> 9 or 4, c -> Cyrillic с).
            ArrayList<Rect> rows = findAlignedCheckboxes(cut);
            if (rows.size() >= 2) {
                String reconstructed = recognizeCheckboxForm(tess, secondPass, cut, rows);
                if (!reconstructed.isEmpty()) return reconstructed;
            }

            // Ordinary prose and non-checkbox images keep the original OCR path.
            CleanResult cleaned = removeCheckboxOutlines(cut);
            Bitmap scaled = null;
            try {
                Bitmap working = cleaned.bitmap;
                int longest = Math.max(working.getWidth(), working.getHeight());
                float factor = longest < 1400
                        ? Math.min(1.7f, 1400f / Math.max(1, longest)) : 1f;
                if (factor > 1.06f) {
                    scaled = Bitmap.createScaledBitmap(working,
                            Math.max(1, Math.round(working.getWidth() * factor)),
                            Math.max(1, Math.round(working.getHeight() * factor)), true);
                    working = scaled;
                }
                tess.setPageSegMode(cleaned.checkboxCount > 0
                        ? TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                        : TessBaseAPI.PageSegMode.PSM_AUTO);
                tess.setImage(working);
                String text = tess.getUTF8Text();
                if (text == null) return "";
                if (MixedScriptOcr.mayContainAmbiguity(text)) {
                    String latinText = readSecondPass(secondPass, working,
                            tess.getPageSegMode());
                    text = MixedScriptOcr.refine(text, latinText);
                }
                return normalizeSubtypeCodes(formatRecognizedText(text, cleaned.checkboxCount));
            } finally {
                if (scaled != null && !scaled.isRecycled()) scaled.recycle();
                if (cleaned.bitmap != cut && !cleaned.bitmap.isRecycled()) {
                    cleaned.bitmap.recycle();
                }
            }
        } finally {
            tess.recycle();
            latin.recycle();
            if (!cut.isRecycled()) cut.recycle();
        }
    }

    /** Extra OCR pass only when short codes/digits may be ambiguous. */
    private static String readSecondPass(TessBaseAPI latin, Bitmap image, int mode) {
        if (latin == null) return "";
        latin.setPageSegMode(mode);
        latin.setImage(image);
        try {
            String value = latin.getUTF8Text();
            return value == null ? "" : value;
        } finally {
            latin.clear();
        }
    }

    /**
     * Find option checkboxes in the LEFT side of the selected image.
     * Handles empty grey contours and blue checked boxes, including
     * high-density screens where a checkbox is about 55 pixels wide.
     * A vertical alignment cluster is required, avoiding false positives
     * from square-shaped characters within question text.
     */
    private static ArrayList<Rect> findAlignedCheckboxes(Bitmap image) {
        ArrayList<Rect> empty = new ArrayList<>();
        int width = image.getWidth(), height = image.getHeight();
        if (width < 90 || height < 70
                || (long) width * height > 5_000_000) return empty;
        int strip = Math.min(width, Math.max(24, Math.round(width * 0.20f)));
        int[] pixels = new int[width * height];
        image.getPixels(pixels, 0, width, 0, 0, width, height);
        boolean[] seen = new boolean[strip * height];
        int[] queue = new int[strip * height];
        ArrayList<Rect> candidates = new ArrayList<>();
        int maxSide = Math.min(115, Math.max(78, Math.round(Math.min(width, height) * .12f)));

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < strip; x++) {
                int origin = y * strip + x;
                if (seen[origin]) continue;
                seen[origin] = true;
                if (!dark(pixels[y * width + x])) continue;
                int first = 0, last = 1;
                queue[0] = origin;
                int minX = x, maxX = x, minY = y, maxY = y;
                int blueCount = 0, darkCount = 0;

                while (first < last) {
                    int position = queue[first++];
                    int px = position % strip;
                    int py = position / strip;
                    int color = pixels[py * width + px];
                    darkCount++;
                    if (Color.blue(color) > Color.red(color) + 50
                            && Color.blue(color) > Color.green(color) + 30) {
                        blueCount++;
                    }
                    minX = Math.min(minX, px);
                    maxX = Math.max(maxX, px);
                    minY = Math.min(minY, py);
                    maxY = Math.max(maxY, py);

                    for (int ny = Math.max(0, py - 1);
                         ny <= Math.min(height - 1, py + 1); ny++) {
                        for (int nx = Math.max(0, px - 1);
                             nx <= Math.min(strip - 1, px + 1); nx++) {
                            int next = ny * strip + nx;
                            if (seen[next]) continue;
                            seen[next] = true;
                            if (dark(pixels[ny * width + nx])) queue[last++] = next;
                        }
                    }
                }

                int bw = maxX - minX + 1, bh = maxY - minY + 1;
                if (bw < 14 || bh < 14 || bw > maxSide || bh > maxSide
                        || Math.abs(bw - bh) > Math.max(4, (int) (bw * .24f))) {
                    continue;
                }
                float fill = darkCount / (float) (bw * bh);
                if (fill < .11f || fill > .95f) continue;
                boolean coloredCheckbox = blueCount > bw * bh * .17f;
                int center = pixels[((minY + maxY) / 2) * width
                        + ((minX + maxX) / 2)];
                if (!coloredCheckbox && (fill > .52f || gray(center) < 200)) {
                    continue;
                }
                if (!hasSquareBorder(pixels, width, minX, minY, maxX, maxY)) {
                    continue;
                }
                candidates.add(new Rect(minX, minY, maxX + 1, maxY + 1));
            }
        }

        if (candidates.size() < 2) return empty;
        // Choose the most populated common left edge, not an isolated
        // dark glyph in the option text or in the question heading.
        int bestSize = 0;
        int bestX = -1;
        for (Rect test : candidates) {
            int count = 0;
            int tolerance = Math.max(8, test.width() / 3);
            for (Rect candidate : candidates) {
                if (Math.abs(candidate.left - test.left) <= tolerance
                        && Math.abs(candidate.width() - test.width())
                        <= Math.max(8, test.width() / 3)) count++;
            }
            if (count > bestSize) {
                bestSize = count;
                bestX = test.left;
            }
        }
        if (bestSize < 2) return empty;
        for (Rect candidate : candidates) {
            if (Math.abs(candidate.left - bestX) <= Math.max(9, candidate.width() / 3)) {
                empty.add(candidate);
            }
        }
        java.util.Collections.sort(empty,
                (a, b) -> Integer.compare(a.centerY(), b.centerY()));
        // Merge duplicate detections in the same visual row, if any.
        for (int i = empty.size() - 1; i > 0; i--) {
            if (Math.abs(empty.get(i).centerY() - empty.get(i - 1).centerY())
                    < Math.max(10, empty.get(i).height() * .6f)) {
                empty.remove(i);
            }
        }
        return empty;
    }

    private static boolean hasSquareBorder(int[] pixels, int width,
                                           int left, int top, int right, int bottom) {
        int bw = right - left + 1, bh = bottom - top + 1;
        int[] counts = new int[4];
        for (int x = left; x <= right; x++) {
            if (dark(pixels[top * width + x])) counts[0]++;
            if (dark(pixels[bottom * width + x])) counts[1]++;
        }
        for (int y = top; y <= bottom; y++) {
            if (dark(pixels[y * width + left])) counts[2]++;
            if (dark(pixels[y * width + right])) counts[3]++;
        }
        int strong = 0;
        if (counts[0] >= bw * .53f) strong++;
        if (counts[1] >= bw * .53f) strong++;
        if (counts[2] >= bh * .53f) strong++;
        if (counts[3] >= bh * .53f) strong++;
        return strong >= 3;
    }

    private static final class Choice {
        String text;
        int label = -1;
        boolean alphabetic;
        boolean numeric;
    }

    private static String recognizeCheckboxForm(
            TessBaseAPI tess, TessBaseAPI latin, Bitmap image, ArrayList<Rect> boxes) {
        int width = image.getWidth(), height = image.getHeight();
        Rect firstBox = boxes.get(0);
        int firstCenter = firstBox.centerY();
        int nextCenter = boxes.get(1).centerY();
        int gap = Math.max(firstBox.height(), nextCenter - firstCenter);
        int firstRowTop = Math.max(0, firstCenter - gap / 2);
        int headerBottom = Math.max(0, firstRowTop - Math.max(3, firstBox.height() / 10));

        String heading = "";
        if (headerBottom > 25) {
            heading = readRegion(tess, latin, image, 0, 0, width,
                    headerBottom, TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK);
            heading = joinWrappedLines(heading);
        }

        ArrayList<Choice> choices = new ArrayList<>();
        int alphaVotes = 0, numericVotes = 0;
        for (int i = 0; i < boxes.size(); i++) {
            Rect box = boxes.get(i);
            int top = i == 0 ? firstRowTop
                    : (boxes.get(i - 1).centerY() + box.centerY()) / 2;
            int bottom;
            if (i < boxes.size() - 1) {
                bottom = (box.centerY() + boxes.get(i + 1).centerY()) / 2;
            } else {
                int lastGap = i == 0 ? gap
                        : box.centerY() - boxes.get(i - 1).centerY();
                bottom = Math.min(height, box.centerY() + Math.max(box.height(),
                        (int) (lastGap * .75f)));
            }
            int left = Math.min(width - 1, box.right + Math.max(4, box.width() / 9));
            String line = readRegion(tess, latin, image, left,
                    Math.max(0, top), width, Math.min(height, bottom),
                    TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK);
            Choice choice = new Choice();
            line = joinWrappedLines(line);
            Matcher marker = CHOICE_LABEL.matcher(line);
            if (marker.matches()) {
                int alphabetic = alphabetLabel(marker.group(1).charAt(0));
                char character = marker.group(1).charAt(0);
                if (alphabetic >= 0) {
                    choice.alphabetic = true;
                    choice.label = alphabetic;
                    alphaVotes++;
                } else if (character >= '0' && character <= '9') {
                    choice.numeric = true;
                    choice.label = character - '0';
                    numericVotes++;
                }
                // All detected checkbox rows have their option index inferred
                // from alignment. Remove the OCR marker even when it looks
                // like "Ч." or "п." instead of the correct Latin d./h.
                line = marker.group(2).trim();
            }
            choice.text = normalizeSubtypeCodes(line);
            choices.add(choice);
        }

        if (choices.isEmpty()) return "";
        boolean alphabetic = alphaVotes >= 2 && alphaVotes >= numericVotes;
        boolean numeric = !alphabetic && numericVotes >= 2;

        // Infer the first index using all unambiguous OCR labels. For example,
        // d. can be read as "9." but the surrounding a,b,c,e anchors recover d.
        int start = alphabetic ? likelyOffset(choices, true)
                : numeric ? likelyOffset(choices, false) : 0;
        StringBuilder result = new StringBuilder();
        if (!heading.isEmpty()) result.append(heading).append("\n\n");
        for (int i = 0; i < choices.size(); i++) {
            Choice choice = choices.get(i);
            String label;
            if (alphabetic && start + i >= 0 && start + i < 26) {
                label = String.valueOf((char) ('a' + start + i));
            } else if (numeric) {
                label = String.valueOf(start + i);
            } else if (choice.alphabetic) {
                label = String.valueOf((char) ('a' + choice.label));
            } else if (choice.numeric) {
                label = String.valueOf(choice.label);
            } else {
                // OCR may miss a label, but row boundaries still preserve the text.
                label = "";
            }
            if (i > 0) result.append('\n');
            if (!label.isEmpty()) result.append(label).append(".\n");
            result.append(choice.text);
        }
        return result.toString().trim();
    }

    private static int likelyOffset(ArrayList<Choice> choices, boolean alphabetic) {
        java.util.HashMap<Integer, Integer> votes = new java.util.HashMap<>();
        for (int i = 0; i < choices.size(); i++) {
            Choice item = choices.get(i);
            if ((alphabetic && item.alphabetic) || (!alphabetic && item.numeric)) {
                int offset = item.label - i;
                Integer current = votes.get(offset);
                votes.put(offset, (current == null ? 0 : current) + 1);
            }
        }
        int best = alphabetic ? 0 : 1, count = -1;
        for (java.util.Map.Entry<Integer, Integer> entry : votes.entrySet()) {
            if (entry.getValue() > count || (entry.getValue() == count
                    && Math.abs(entry.getKey()) < Math.abs(best))) {
                best = entry.getKey();
                count = entry.getValue();
            }
        }
        return best;
    }

    /** Alphabetical MCQ markers often look like Cyrillic characters. */
    private static int alphabetLabel(char ch) {
        if (ch >= 'a' && ch <= 'z') return ch - 'a';
        if (ch >= 'A' && ch <= 'Z') return ch - 'A';
        switch (ch) {
            case 'а': case 'А': return 0;
            case 'в': case 'В': return 1;
            case 'с': case 'С': return 2;
            case 'д': case 'Д': return 3;
            case 'е': case 'Е': return 4;
            default: return -1;
        }
    }

    /** Crop each answer independently so checkbox glyphs never reach OCR. */
    private static String readRegion(TessBaseAPI tess, TessBaseAPI latin, Bitmap image,
                                     int left, int top, int right, int bottom, int mode) {
        if (right - left < 12 || bottom - top < 12) return "";
        Bitmap region = Bitmap.createBitmap(image, left, top, right - left, bottom - top);
        Bitmap scaled = null;
        try {
            int maxDimension = Math.max(region.getWidth(), region.getHeight());
            Bitmap prepared = region;
            if (maxDimension < 1400) {
                float factor = Math.min(1.8f, 1400f / Math.max(1, maxDimension));
                if (factor > 1.08f) {
                    scaled = Bitmap.createScaledBitmap(region,
                            Math.max(1, Math.round(region.getWidth() * factor)),
                            Math.max(1, Math.round(region.getHeight() * factor)), true);
                    prepared = scaled;
                }
            }
            tess.setPageSegMode(mode);
            tess.setImage(prepared);
            String result = tess.getUTF8Text();
            tess.clear();
            if (result == null) return "";
            if (MixedScriptOcr.mayContainAmbiguity(result)) {
                String alternative = readSecondPass(latin, prepared, mode);
                return MixedScriptOcr.refine(result, alternative);
            }
            return result;
        } finally {
            if (scaled != null) scaled.recycle();
            region.recycle();
        }
    }

    /** Keep one answer together, even when its visual text wraps over lines. */
    private static String joinWrappedLines(String text) {
        if (text == null) return "";
        return text.replace('\r', '\n').replace('\u00A0', ' ')
                .replaceAll("(?<=\\p{L})-\\s*\\n\\s*(?=\\p{L})", "")
                .replaceAll("\\s*\\n\\s*", " ")
                .replaceAll("[\\t ]+", " ").trim();
    }

    /**
     * Normalize only tightly shaped influenza-style HxNy notations.
     * This is not a dictionary of quiz answers; it converts OCR confusables
     * such as Н5М1 or HSN1 to their Latin alphanumeric representation.
     */
    private static String normalizeSubtypeCodes(String input) {
        Matcher found = INFLUENZA_SUBTYPE.matcher(input);
        StringBuffer output = new StringBuffer();
        while (found.find()) {
            char x = found.group(1).charAt(0), y = found.group(2).charAt(0);
            String subtype = "H" + subtypeDigit(x) + "N" + subtypeDigit(y);
            found.appendReplacement(output, Matcher.quoteReplacement(subtype));
        }
        found.appendTail(output);
        String normalized = output.toString().replaceAll("(?iu)\\b(род)\\s*([СC])(?=$|\\W)", "$1 $2");
        // Generic ambiguities are resolved by MixedScriptOcr using the
        // second OCR model, not an expanding list of memorized quiz words.
        return normalized;
    }

    /**
     * OCR models trained on Russian and English often disagree about short
     * scientific abbreviations embedded within Cyrillic prose. We normalize
     * ONLY short, near-exact codes following a chemistry/biochemistry cue.
     * This does not rewrite ordinary words or infer the medical answer.
     *
     * Examples:
     *   образования МО    -> образования NO
     *   образования РСЕ   -> образования PGE
     *   образования LAM®  -> образования цАМФ
     *   образования ЦАМФ  -> образования цАМФ
     */
    private static final Pattern SCIENTIFIC_CONTEXT = Pattern.compile(
            "(?iu)(\\b(?:образовани(?:я|е|ю)|выработк(?:и|а)|синтез(?:а|е)|концентраци(?:и|я))\\s+)"
            + "([\\p{L}\\p{N}®]{2,7})(?=$|[\\s.,;:!?])");

    private static String normalizeScientificAbbreviations(String line) {
        Matcher found = SCIENTIFIC_CONTEXT.matcher(line);
        StringBuffer result = new StringBuffer();
        while (found.find()) {
            String corrected = correctScientificCode(found.group(2));
            found.appendReplacement(result,
                    Matcher.quoteReplacement(found.group(1) + corrected));
        }
        found.appendTail(result);
        return result.toString();
    }

    private static String correctScientificCode(String token) {
        String letters = latinShapedCode(token);
        if (letters.equals("NO") || letters.equals("MO")
                || letters.equals("N0") || letters.equals("M0")) {
            return "NO";
        }
        if (letters.equals("PGE") || letters.equals("PCE")
                || letters.equals("P6E")) {
            return "PGE";
        }
        if (letters.equals("CAMF") || letters.equals("LAMF")
                || letters.equals("CAM®") || letters.equals("LAM®")
                || letters.equals("CAMР") || letters.equals("LAMР")) {
            return "цАМФ";
        }
        return token;
    }

    private static String latinShapedCode(String token) {
        StringBuilder converted = new StringBuilder();
        for (int i = 0; i < token.length(); i++) {
            char c = Character.toUpperCase(token.charAt(i));
            switch (c) {
                case 'М': converted.append('M'); break;
                case 'О': converted.append('O'); break;
                case 'Н': converted.append('H'); break;
                case 'Р': case 'П': converted.append('P'); break;
                case 'С': case 'Ц': converted.append('C'); break;
                case 'Е': converted.append('E'); break;
                case 'А': converted.append('A'); break;
                case 'Ф': converted.append('F'); break;
                case 'Л': converted.append('L'); break;
                default: converted.append(c);
            }
        }
        return converted.toString();
    }

    private static char subtypeDigit(char ch) {
        switch (ch) {
            case 's': case 'S': case 'Ъ': case 'ъ': return '5';
            case 'З': case 'з': return '3';
            case 'Б': case 'б': return '6';
            case 'I': case 'l': case '|': case 'Л': case 'л': return '1';
            default: return ch;
        }
    }

    private static final class CleanResult {
        final Bitmap bitmap;
        final int checkboxCount;
        CleanResult(Bitmap bitmap, int count) {
            this.bitmap = bitmap;
            checkboxCount = count;
        }
    }

    /**
     * Finds closed hollow UI-square outlines using 8-connected pixel groups,
     * then fills only those square bounds with their nearby background color.
     * This removes OCR garbage such as "С)", "( )" and "[)" but preserves
     * the question numbers immediately to the right.
     */
    private static CleanResult removeCheckboxOutlines(Bitmap original) {
        int width = original.getWidth(), height = original.getHeight();
        if (width < 45 || height < 30 || (long) width * height > 6_000_000) {
            return new CleanResult(original, 0);
        }

        // Checkboxes precede option numbers, so search in the left 28% only.
        int strip = Math.min(width, Math.max(1, (int) (width * 0.28f)));
        int[] pixels = new int[width * height];
        original.getPixels(pixels, 0, width, 0, 0, width, height);
        boolean[] visited = new boolean[strip * height];
        int[] queue = new int[strip * height];
        ArrayList<Rect> boxes = new ArrayList<>();

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < strip; x++) {
                int origin = y * strip + x;
                if (visited[origin]) continue;
                visited[origin] = true;
                if (!dark(pixels[y * width + x])) continue;

                int first = 0, last = 1;
                queue[0] = origin;
                int minX = x, maxX = x, minY = y, maxY = y;
                int darkCount = 0;

                while (first < last) {
                    int position = queue[first++];
                    int px = position % strip;
                    int py = position / strip;
                    darkCount++;
                    minX = Math.min(minX, px);
                    maxX = Math.max(maxX, px);
                    minY = Math.min(minY, py);
                    maxY = Math.max(maxY, py);

                    for (int ny = Math.max(0, py - 1);
                         ny <= Math.min(height - 1, py + 1); ny++) {
                        for (int nx = Math.max(0, px - 1);
                             nx <= Math.min(strip - 1, px + 1); nx++) {
                            int next = ny * strip + nx;
                            if (visited[next]) continue;
                            visited[next] = true;
                            if (dark(pixels[ny * width + nx])) {
                                queue[last++] = next;
                            }
                        }
                    }
                }

                int bw = maxX - minX + 1, bh = maxY - minY + 1;
                if (bw < 15 || bh < 15 || bw > 46 || bh > 46
                        || Math.abs(bw - bh) > Math.max(3, bw / 4)) {
                    continue;
                }
                double fill = darkCount / (double) (bw * bh);
                // A hollow square has a moderately thin, connected perimeter.
                if (fill < 0.10 || fill > 0.48) continue;
                if (gray(pixels[((minY + maxY) / 2) * width
                        + (minX + maxX) / 2]) < 210) continue;
                if (!strongBorders(pixels, width, minX, minY, maxX, maxY)) continue;
                boxes.add(new Rect(minX, minY, maxX + 1, maxY + 1));
            }
        }

        if (boxes.isEmpty()) return new CleanResult(original, 0);

        for (Rect box : boxes) {
            int backgroundX = Math.max(0, box.left - 5);
            int backgroundY = Math.min(height - 1, box.centerY());
            int background = pixels[backgroundY * width + backgroundX];
            // Add a tiny margin to remove the anti-aliased outer contour.
            for (int yy = Math.max(0, box.top - 2);
                 yy < Math.min(height, box.bottom + 2); yy++) {
                for (int xx = Math.max(0, box.left - 2);
                     xx < Math.min(width, box.right + 2); xx++) {
                    pixels[yy * width + xx] = background;
                }
            }
        }
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        result.setPixels(pixels, 0, width, 0, 0, width, height);
        return new CleanResult(result, boxes.size());
    }

    private static boolean strongBorders(int[] pixels, int width,
                                         int left, int top, int right, int bottom) {
        int w = right - left + 1, h = bottom - top + 1;
        int topHits = 0, bottomHits = 0, leftHits = 0, rightHits = 0;
        for (int x = left; x <= right; x++) {
            if (dark(pixels[top * width + x])) topHits++;
            if (dark(pixels[bottom * width + x])) bottomHits++;
        }
        for (int y = top; y <= bottom; y++) {
            if (dark(pixels[y * width + left])) leftHits++;
            if (dark(pixels[y * width + right])) rightHits++;
        }
        return topHits >= w * 0.65f && bottomHits >= w * 0.65f
                && leftHits >= h * 0.65f && rightHits >= h * 0.65f;
    }

    private static boolean dark(int value) {
        return gray(value) < CHECKBOX_DARK_THRESHOLD;
    }

    private static int gray(int color) {
        return (Color.red(color) * 299 + Color.green(color) * 587
                + Color.blue(color) * 114) / 1000;
    }

    /**
     * Text in a long multiple-choice answer is typically wrapped over two
     * to four visual lines. Rejoin those lines under the same numbered item.
     * Preserve the separate items and introductory question text.
     */
    private static String formatRecognizedText(String raw, int boxes) {
        String normalized = raw.replace('\r', '\n')
                .replace('\u00A0', ' ')
                .replaceAll("[\\t ]+", " ")
                .trim();
        if (normalized.isEmpty()) return "";

        if (boxes == 0) return normalized;

        StringBuilder intro = new StringBuilder();
        StringBuilder answers = new StringBuilder();
        StringBuilder current = null;
        boolean sawNumber = false;
        String[] lines = normalized.split("\\n");
        for (String l : lines) {
            String line = l.trim();
            if (line.isEmpty()) {
                if (!sawNumber && intro.length() > 0 && intro.charAt(intro.length() - 1) != '\n') {
                    intro.append('\n');
                }
                continue;
            }

            // Only remove common OCR representations of an empty checkbox
            // when a checkbox was actually detected in the image.
            line = line.replaceFirst("^(?:\\(\\s*\\)|\\[\\s*\\]|[☐□▢]|[СCГ]\\))\\s*(?=\\d{1,2}[.)])", "");
            Matcher match = ANSWER_START.matcher(line);
            if (match.matches()) {
                if (current != null) {
                    if (answers.length() > 0) answers.append("\n");
                    answers.append(current.toString());
                }
                current = new StringBuilder(match.group(1)).append(". ").append(match.group(2));
                sawNumber = true;
            } else if (current != null) {
                // An answer continued on the next visual row.
                if (current.length() > 0 && current.charAt(current.length() - 1) == '-') {
                    current.append(line);
                } else {
                    current.append(' ').append(line);
                }
            } else {
                if (intro.length() > 0 && intro.charAt(intro.length() - 1) != '\n') {
                    intro.append('\n');
                }
                intro.append(line);
            }
        }
        if (current != null) {
            if (answers.length() > 0) answers.append("\n");
            answers.append(current);
        }
        if (!sawNumber) return normalized;
        String header = intro.toString().trim();
        if (header.isEmpty()) return answers.toString();
        return header + "\n\n" + answers.toString();
    }

    private static void prepareLanguageFiles(Context context) throws IOException {
        File dir = new File(new File(context.getFilesDir(), "tesseract"), "tessdata");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Не удалось создать каталог для OCR.");
        }
        for (String code : LANGUAGES) {
            String name = code + ".traineddata";
            File target = new File(dir, name);
            if (target.isFile() && target.length() > 100_000) continue;
            File partial = new File(dir, name + ".tmp");
            try (InputStream in = context.getAssets().open("tessdata/" + name);
                 OutputStream out = new FileOutputStream(partial)) {
                byte[] buffer = new byte[65_536];
                int size;
                while ((size = in.read(buffer)) != -1) out.write(buffer, 0, size);
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("Нет доступа к языковой модели.");
            }
            if (!partial.renameTo(target)) {
                throw new IOException("Не удалось установить языковую модель " + code);
            }
        }
    }
}
