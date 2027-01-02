package com.thedrack.jarvismobile.remote;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * v5.3 phone-side voice input: system SpeechRecognizer (pt-BR,
 * partial results). Speech output moved to VoiceService in v5.4
 * (exclusive phone|projector routing); this class only listens.
 *
 * Everything is lazy: constructing this object touches no
 * microphone, and RemotePageActivity only constructs it on the first
 * mic tap, so opening the Remote never touches
 * mic/Bluetooth/sensor for voice. The caller owns permission
 * (RECORD_AUDIO) and the VoiceState machine; this class only
 * reports events. All callbacks arrive on the main thread
 * (SpeechRecognizer requirement).
 */
final class VoiceInput {
    interface Listener {
        void onPartial(String text);
        void onFinal(List<String> alternatives);
        /** Clear pt-BR message; state returns to idle. */
        void onListenError(String message);
    }

    private final Context context;
    private final Listener listener;
    private SpeechRecognizer recognizer;
    private boolean listening;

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

    void shutdown() {
        cancelListening();
        try {
            if (recognizer != null) recognizer.destroy();
        } catch (Throwable ignored) {}
        recognizer = null;
    }
}
