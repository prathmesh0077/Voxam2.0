package dev.voxam.providers;

public interface TextToSpeech {
    byte[] synthesize(String question, String language);
}
