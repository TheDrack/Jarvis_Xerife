package com.thedrackjesus.jarvisremotehid;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * v5.3 phone-side voice I/O: system SpeechRecognizer (pt-BR,
 * partial results) and local TextToSpeech fallback (pt-BR).
 *
 * Everything is lazy: constructing this object touches neither
 * microphone nor TTS engine, and MainActivity only constructs it
 * on the first mic tap, so opening the Remote never touches
 * mic/Bluetooth/sensor for voice. The caller owns permission
 * (RECORD_AUDIO) and the VoiceState machine; this class only
 * reports events. All callbacks arrive on the main thread
 * (SpeechRecognizer requirement; TTS progress is re-posted by
 * the caller through its handler when needed).
 */
final class VoiceInput {
    interface Listener {
        void onPartial(String text);
        void onFinal(List<String> alternatives);
        /** Clear pt-BR message; state returns to idle. */
        void onListenError(String message);
        void onSpeechDone();
        void onSpeechError(String message);
    }

    private final Context context;
    private final Listener listener;
    private SpeechRecognizer recognizer;
    private boolean listening;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean ttsFailed;
    private String pendingSpeech;
    private int utteranceSeq;

    VoiceInput(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    /** Only call on mic tap, never on app open. */
    static boolean recognitionAvailable(Context context) {
        try {
            return SpeechRecognizer.isRecognitionAvailable(context);
        } catch (Throwable t) {
            return false;
        }
    }

    boolean isListening() { return listening; }

    void startListening() {
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer
                        .createSpeechRecognizer(context);
                if (recognizer == null) {
                    listener.onListenError(
                            "Este celular n\u00e3o tem servi\u00e7o "
                            + "de reconhecimento de voz.");
                    return;
                }
                recognizer.setRecognitionListener(recognitionListener);
            }
            Intent intent = new Intent(
                    RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR");
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,
                    "pt-BR");
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                    true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE,
                    context.getPackageName());
            // Short commands: do not wait long after speech ends.
            intent.putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    1200L);
            intent.putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    800L);
            listening = true;
            recognizer.startListening(intent);
        } catch (Throwable t) {
            listening = false;
            listener.onListenError(
                    "N\u00e3o consegui iniciar o reconhecimento de "
                    + "voz neste celular.");
        }
    }

    void cancelListening() {
        listening = false;
        try {
            if (recognizer != null) recognizer.cancel();
        } catch (Throwable ignored) {}
    }

    private final RecognitionListener recognitionListener =
            new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}

        @Override public void onPartialResults(Bundle partial) {
            List<String> texts = textsFrom(partial);
            if (!texts.isEmpty() && !texts.get(0).trim().isEmpty()) {
                listener.onPartial(texts.get(0).trim());
            }
        }

        @Override public void onResults(Bundle results) {
            listening = false;
            List<String> texts = textsFrom(results);
            if (texts.isEmpty()) {
                listener.onListenError(
                        VoiceActions.recognizerErrorMessage(7));
                return;
            }
            listener.onFinal(texts);
        }

        @Override public void onError(int error) {
            listening = false;
            listener.onListenError(
                    VoiceActions.recognizerErrorMessage(error));
        }
    };

    private static List<String> textsFrom(Bundle bundle) {
        List<String> out = new ArrayList<>();
        if (bundle == null) return out;
        ArrayList<String> texts = bundle.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION);
        if (texts != null) {
            for (String t : texts) {
                if (t != null && !t.trim().isEmpty()) out.add(t.trim());
            }
        }
        return out;
    }

    // ------------------------------------------ local TTS fallback

    /**
     * Speak on the phone. The engine is created on first use and
     * the utterance queues until init finishes; init/language
     * failure reports onSpeechError instead of staying silent.
     */
    void speakLocal(final String text) {
        if (text == null || text.trim().isEmpty()) {
            listener.onSpeechDone();
            return;
        }
        try {
            if (tts == null) {
                pendingSpeech = text;
                tts = new TextToSpeech(context,
                        new TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) {
                        if (status != TextToSpeech.SUCCESS) {
                            ttsFailed = true;
                            pendingSpeech = null;
                            listener.onSpeechError(
                                    "A voz do celular n\u00e3o "
                                    + "est\u00e1 dispon\u00edvel.");
                            return;
                        }
                        int lang = tts.setLanguage(
                                new Locale("pt", "BR"));
                        if (lang == TextToSpeech.LANG_MISSING_DATA
                                || lang
                                        == TextToSpeech.LANG_NOT_SUPPORTED) {
                            ttsFailed = true;
                            pendingSpeech = null;
                            listener.onSpeechError(
                                    "A voz em portugu\u00eas do "
                                    + "celular n\u00e3o est\u00e1 "
                                    + "instalada.");
                            return;
                        }
                        ttsReady = true;
                        tts.setOnUtteranceProgressListener(
                                utteranceListener);
                        String pending = pendingSpeech;
                        pendingSpeech = null;
                        if (pending != null) speakNow(pending);
                    }
                });
                return;
            }
            if (ttsFailed) {
                listener.onSpeechError(
                        "A voz do celular n\u00e3o est\u00e1 "
                        + "dispon\u00edvel.");
                return;
            }
            if (!ttsReady) {
                pendingSpeech = text;
                return;
            }
            speakNow(text);
        } catch (Throwable t) {
            listener.onSpeechError(
                    "A voz do celular n\u00e3o est\u00e1 "
                    + "dispon\u00edvel.");
        }
    }

    private void speakNow(String text) {
        String id = "jarvis-voice-" + (++utteranceSeq);
        int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH,
                null, id);
        if (result == TextToSpeech.ERROR) {
            listener.onSpeechError(
                    "A voz do celular n\u00e3o conseguiu falar.");
        }
    }

    private final UtteranceProgressListener utteranceListener =
            new UtteranceProgressListener() {
        @Override public void onStart(String utteranceId) {}
        @Override public void onDone(String utteranceId) {
            listener.onSpeechDone();
        }
        @Override public void onError(String utteranceId) {
            listener.onSpeechError(
                    "A voz do celular parou de falar.");
        }
        @Override public void onStop(String utteranceId,
                                     boolean interrupted) {
            listener.onSpeechDone();
        }
    };

    void stopSpeaking() {
        pendingSpeech = null;
        try {
            if (tts != null) tts.stop();
        } catch (Throwable ignored) {}
    }

    void shutdown() {
        cancelListening();
        try {
            if (recognizer != null) recognizer.destroy();
        } catch (Throwable ignored) {}
        recognizer = null;
        stopSpeaking();
        try {
            if (tts != null) tts.shutdown();
        } catch (Throwable ignored) {}
        tts = null;
        ttsReady = false;
    }
}
