package com.thedrackjesus.jarvisremotehid;

public class ConnectFlowTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        ConnectFlow.State s = ConnectFlow.State.IDLE;
        s = ConnectFlow.next(s, ConnectFlow.Event.OPEN);
        check(s == ConnectFlow.State.CHECKING, "open checks");
        s = ConnectFlow.next(s, ConnectFlow.Event.CHECK_FAIL);
        check(s == ConnectFlow.State.REDISCOVERING,
                "fail rediscovers silently first");
        s = ConnectFlow.next(s, ConnectFlow.Event.REDISCOVERY_FAIL);
        check(s == ConnectFlow.State.INSTRUCTIONS
                && ConnectFlow.showInstructions(s),
                "still failing shows instructions");
        s = ConnectFlow.next(s, ConnectFlow.Event.SCAN_TAPPED);
        check(s == ConnectFlow.State.SCANNING
                && ConnectFlow.showScanner(s), "scan opens camera");
        s = ConnectFlow.next(s, ConnectFlow.Event.QR_INVALID);
        check(s == ConnectFlow.State.SCANNING,
                "invalid QR keeps scanning");
        s = ConnectFlow.next(s, ConnectFlow.Event.QR_READ);
        check(s == ConnectFlow.State.VALIDATING, "read validates");
        s = ConnectFlow.next(s, ConnectFlow.Event.VALIDATE_FAIL);
        check(s == ConnectFlow.State.INSTRUCTIONS,
                "bad QR returns to instructions, old config kept");
        s = ConnectFlow.next(s, ConnectFlow.Event.SCAN_TAPPED);
        s = ConnectFlow.next(s, ConnectFlow.Event.CAMERA_DENIED);
        check(s == ConnectFlow.State.INSTRUCTIONS,
                "camera denied returns to instructions");
        s = ConnectFlow.next(s, ConnectFlow.Event.SCAN_TAPPED);
        s = ConnectFlow.next(s, ConnectFlow.Event.QR_READ);
        s = ConnectFlow.next(s, ConnectFlow.Event.VALIDATE_OK);
        check(s == ConnectFlow.State.CONNECTED, "valid QR connects");

        // Happy paths without instructions.
        check(ConnectFlow.next(ConnectFlow.State.CHECKING,
                ConnectFlow.Event.CHECK_OK)
                == ConnectFlow.State.CONNECTED, "saved projector ok");
        check(ConnectFlow.next(ConnectFlow.State.REDISCOVERING,
                ConnectFlow.Event.REDISCOVERY_OK)
                == ConnectFlow.State.CONNECTED, "IP change recovered");
        check(ConnectFlow.next(ConnectFlow.State.INSTRUCTIONS,
                ConnectFlow.Event.DISMISSED)
                == ConnectFlow.State.IDLE, "dismiss closes help");
        System.out.println("ConnectFlowTest OK");
    }
}
