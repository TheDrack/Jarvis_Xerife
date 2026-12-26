package com.thedrackjesus.jarvisremotehid;

public class TutorialTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // Content coverage: every promised topic has a step.
        check(Tutorial.stepCount() >= 10, "at least 10 steps");
        String all = "";
        for (int i = 0; i < Tutorial.stepCount(); i++) {
            Tutorial.Step s = Tutorial.stepAt(i);
            check(s.title != null && !s.title.isEmpty(), "title " + i);
            check(s.body != null && s.body.length() > 30, "body " + i);
            all += s.title + " " + s.body + "\n";
        }
        String[] topics = {"Ligar", "YouTube", "celular", "Volume",
                "Atalhos", "Laser", "Home", "Voltar", "IA",
                "Problemas", "Segurança"};
        for (String t : topics) {
            check(all.contains(t), "covers topic: " + t);
        }

        // All four guided practices exist exactly once.
        Tutorial.Action[] practices = {Tutorial.Action.HOME,
                Tutorial.Action.VOLUME, Tutorial.Action.SHORTCUTS,
                Tutorial.Action.LASER};
        for (Tutorial.Action a : practices) {
            int found = 0;
            for (int i = 0; i < Tutorial.stepCount(); i++) {
                if (Tutorial.stepAt(i).action == a) found++;
            }
            check(found == 1, "one practice step for " + a);
        }

        // Navigation: next/prev clamp, last next completes.
        Tutorial.State st = new Tutorial.State();
        check(st.isFirst() && st.shouldAutoShow(), "first open auto-shows");
        check(st.progressPercent() > 0, "progress starts above 0");
        st.prev();
        check(st.index == 0, "prev clamps at 0");
        st.next();
        check(st.index == 1, "next advances");
        st.prev();
        check(st.index == 0, "prev goes back");
        for (int i = 0; i < Tutorial.stepCount() + 5; i++) st.next();
        check(st.isLast() && st.done, "next past end completes");
        check(st.progressPercent() == 100, "progress 100 at end");
        check(!st.shouldAutoShow(), "done never auto-shows");

        // Skip keeps progress for resume, never auto-shows again.
        Tutorial.State sk = new Tutorial.State(4, false, false);
        sk.skipTutorial();
        check(!sk.shouldAutoShow(), "skipped does not auto-show");
        check(sk.index == 4 && sk.inProgress(), "skip keeps resume point");

        // Restart (repetir) goes back to the beginning.
        sk.restart();
        check(sk.index == 0 && !sk.done && !sk.inProgress(),
                "restart resets");

        // Practice: wrong action does nothing, right one advances
        // exactly one step; non-practice steps ignore actions.
        Tutorial.State pr = new Tutorial.State();
        check(!pr.onAction(Tutorial.Action.HOME),
                "welcome ignores actions");
        check(pr.index == 0, "ignored action does not advance");
        int vol = -1;
        for (int i = 0; i < Tutorial.stepCount(); i++) {
            if (Tutorial.stepAt(i).action == Tutorial.Action.VOLUME) {
                vol = i;
            }
        }
        pr = new Tutorial.State(vol, true, false);
        check(!pr.onAction(Tutorial.Action.HOME),
                "wrong practice action ignored");
        check(pr.index == vol, "wrong action keeps step");
        check(pr.onAction(Tutorial.Action.VOLUME),
                "right practice action accepted");
        check(pr.index == vol + 1, "practice advances one step");
        check(!pr.onAction(null), "null action ignored");
        check(!pr.onAction(Tutorial.Action.NONE), "NONE ignored");

        // Restore clamps corrupt/out-of-range saved progress.
        check(new Tutorial.State(-9, true, false).index == 0,
                "negative restore clamps");
        check(new Tutorial.State(999, true, false).isLast(),
                "huge restore clamps to last");
        check(Tutorial.stepAt(-1) == Tutorial.stepAt(0),
                "stepAt clamps low");
        check(Tutorial.stepAt(999)
                == Tutorial.stepAt(Tutorial.stepCount() - 1),
                "stepAt clamps high");

        // Practice steps are skippable via next (never trap).
        Tutorial.State trap = new Tutorial.State(vol, true, false);
        trap.next();
        check(trap.index == vol + 1, "practice step skippable");

        System.out.println("TutorialTest OK");
    }
}
