package dev.voxam.exam;

final class ExamRules {
    private ExamRules() {}

    static String next(String phase, long elapsed, int score, int pass, int initial, int cap) {
        if (elapsed >= cap * 1000L) return "EVALUATED";
        if (phase.equals("EXTENDED")) return score >= pass ? "EVALUATED" : phase;
        if (elapsed < initial * 1000L) return phase;
        return score >= pass ? "EVALUATED" : "EXTENDED";
    }
}
