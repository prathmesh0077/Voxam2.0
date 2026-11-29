package dev.voxam.providers;

public interface LanguageModel {
    String question(String context, String criterion, String history, int difficulty, String language);
    String translate(String question, String language);
    Award grade(String criterion, int maxPoints, String question, String transcript, String context);

    record Award(int points, String justification, boolean uncertain) {}

    final class RateLimited extends RuntimeException {
        private final long retryAfterMillis;

        public RateLimited(long retryAfterMillis) {
            this.retryAfterMillis = retryAfterMillis;
        }

        public long retryAfterMillis() { return retryAfterMillis; }
    }
}
