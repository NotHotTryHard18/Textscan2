package io.github.phototext;

/** No Android runtime required; exercises general OCR confusables. */
public final class MixedScriptOcrTest {
    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected [" + expected + "] but received [" + actual + "]");
        }
    }
    public static void main(String[] args) {
        // Do not turn Roman numeral I or Latin uppercase I into number 1.
        expect("II", MixedScriptOcr.refine("II", "11"));
        expect("I тип", MixedScriptOcr.refine("I тип", "1 tnn"));
        expect("IL-1", MixedScriptOcr.refine("IL-1", "1L-1"));
        expect("IL-1", MixedScriptOcr.refine("1L-1", "IL-1"));

        // A numeric run with two existing numbers can safely normalize O/I.
        expect("101", MixedScriptOcr.refine("1O1", "101"));
        expect("5112", MixedScriptOcr.refine("5I12", "5112"));
        expect("1.5", MixedScriptOcr.refine("I.5", "1.5"));
        expect("101", MixedScriptOcr.refine("lO1", "101"));
        expect("O2", MixedScriptOcr.refine("O2", "02"));
        expect("IL1", MixedScriptOcr.refine("IL1", "111"));

        // Keep preexisting correct digits even when English OCR mistakes them.
        expect("H1N1", MixedScriptOcr.refine("H1N1", "HIN1"));
        expect("CD4", MixedScriptOcr.refine("CD4", "CD4"));
        expect("IgG", MixedScriptOcr.refine("IgG", "IgG"));

        // Recover mixed Latin/Cyrillic codes, but do not Latinize Russian text.
        expect("H5N1", MixedScriptOcr.refine("Н5N1", "H5N1"));
        expect("образования NO", MixedScriptOcr.refine(
                "образования МО", "o6pa30BaHua NO"));
        expect("образование", MixedScriptOcr.refine(
                "образование", "o6pa3oBaHne"));
        expect("повышение", MixedScriptOcr.refine(
                "повышение", "noBblweHne"));

        // Preserve numbers and line endings in original copied text.
        expect("2. H1N1\n3. 1250", MixedScriptOcr.refine(
                "2. H1N1\n3. 1250", "2. HIN1\n3. I25O"));

        System.out.println("MixedScriptOcrTest: all checks passed");
    }
}
