package dev.voxam.providers;

public interface SpeechToText {
    String transcribe(byte[] wav);
}
