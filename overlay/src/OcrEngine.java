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

    public static String recognize(Context context, Bitmap image, Rect selection) throws Exception {
        prepareLanguageFiles(context.getApplicationContext());

        Rect safe = new Rect(selection);
        if (!safe.intersect(0, 0, image.getWidth(), image.getHeight()) || safe.isEmpty()) {
            return "";
        }

        Bitmap cut = Bitmap.createBitmap(image, safe.left, safe.top,
                safe.width(), safe.height());
        CleanResult cleaned = null;
        Bitmap scaled = null;
        TessBaseAPI tess = new TessBaseAPI();
        try {
            cleaned = removeCheckboxOutlines(cut);
            Bitmap prepared = cleaned.bitmap;

            // Text close to 2+ pixels per thin stroke is more stable; avoid
            // blowing up a large full-screen selection and using extra RAM.
            int longest = Math.max(prepared.getWidth(), prepared.getHeight());
            float factor = longest < 1400
                    ? Math.min(1.7f, 1400f / Math.max(1, longest)) : 1f;
            Bitmap working = prepared;
            if (factor > 1.06f) {
                scaled = Bitmap.createScaledBitmap(prepared,
                        Math.max(1, Math.round(prepared.getWidth() * factor)),
                        Math.max(1, Math.round(prepared.getHeight() * factor)), true);
                working = scaled;
            }

            File home = new File(context.getFilesDir(), "tesseract");
            // Russian/English recognises both Cyrillic and Latin answers; the
            // Belarusian model is still bundled for the photo OCR mode.
            if (!tess.init(home.getAbsolutePath(), "rus+eng")) {
                throw new IOException("Не удалось загрузить языковые модели распознавания.");
            }
            // PSM_SINGLE_BLOCK keeps numbered answers in order when boxes exist.
            // Other selections retain automatic layout handling.
            tess.setPageSegMode(cleaned.checkboxCount > 0
                    ? TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                    : TessBaseAPI.PageSegMode.PSM_AUTO);
            tess.setImage(working);
            String raw = tess.getUTF8Text();
            if (raw == null) return "";
            return formatRecognizedText(raw, cleaned.checkboxCount);
        } finally {
            tess.recycle();
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (cleaned != null && cleaned.bitmap != cut
                    && !cleaned.bitmap.isRecycled()) cleaned.bitmap.recycle();
            if (!cut.isRecycled()) cut.recycle();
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
