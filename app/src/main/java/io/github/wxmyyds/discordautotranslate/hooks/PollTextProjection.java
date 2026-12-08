package io.github.wxmyyds.discordautotranslate.hooks;

import io.github.wxmyyds.discordautotranslate.core.StateStore;

/** Plain native Poll labels: state-only display selection, never requests or model mutation. */
final class PollTextProjection {
    private PollTextProjection() {}

    static String display(String original, StateStore.Entry state, CardState.Card card) {
        return display(original, state, card, false);
    }

    static String display(String original, StateStore.Entry state, CardState.Card card, boolean bilingual) {
        if (card == null || card.showingOriginal() || state == null
                || state.status != StateStore.Status.TRANSLATED || state.translatedText == null) return original;
        return bilingual && original != null && !original.isEmpty()
                ? original + "\n\n" + state.translatedText : state.translatedText;
    }
}
