import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Real system-pointer route for the HY320.
 *
 * Run as shell/root through app_process (the launcher uid cannot open
 * /dev/uhid: it is 0660 uhid:uhid). Creates a virtual HID mouse, so
 * Android's InputReader draws the real system pointer and reports are
 * real clicks in any app. The launcher sends relative reports to the
 * loopback UDP port below; nothing is exposed on the LAN by this helper.
 *
 * Packet: secret bytes + ':' + four signed bytes [dx, dy, buttons,
 * wheel]. The secret comes from the shell-owned 0600 file in args[0]
 * (same contract as JarvisInputHelper); without it the helper refuses
 * to start -- loopback alone is not authentication, any local app
 * could otherwise inject mouse or destroy the device. A packet with
 * buttons=0x7f destroys the device and exits (rollback).
 */
public final class JarvisUhidMouse {
    private static final int UHID_DESTROY = 1;
    private static final int UHID_CREATE2 = 11;
    private static final int UHID_INPUT2 = 12;
    private static final int BUS_USB = 0x03;
    private static final int UDP_PORT = 18768;

    // Standard relative mouse: 3 buttons + padding, X/Y/wheel -127..127.
    private static final byte[] REPORT_DESCRIPTOR = {
        0x05, 0x01, 0x09, 0x02, (byte) 0xa1, 0x01, 0x09, 0x01,
        (byte) 0xa1, 0x00, 0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
        0x15, 0x00, 0x25, 0x01, (byte) 0x95, 0x03, 0x75, 0x01,
        (byte) 0x81, 0x02, (byte) 0x95, 0x01, 0x75, 0x05,
        (byte) 0x81, 0x03, 0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
        0x09, 0x38, 0x15, (byte) 0x81, 0x25, 0x7f, 0x75, 0x08,
        (byte) 0x95, 0x03, (byte) 0x81, 0x06, (byte) 0xc0, (byte) 0xc0
    };

    private JarvisUhidMouse() {}

    public static void main(String[] args) throws Exception {
        String secret = "";
        if (args.length > 0) {
            try {
                secret = new String(java.nio.file.Files.readAllBytes(
                        new java.io.File(args[0]).toPath()),
                        StandardCharsets.UTF_8).trim();
            } catch (Exception ignored) { secret = ""; }
        }
        if (secret.isEmpty()) {
            System.out.println("jarvis_uhid_refused_no_secret");
            System.out.flush();
            return;
        }
        final byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        FileOutputStream out = new FileOutputStream("/dev/uhid");
        FileInputStream in = new FileInputStream("/dev/uhid");
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4380];
            try {
                while (true) {
                    int n = in.read(buf);
                    if (n < 4) break;
                    int type = ByteBuffer.wrap(buf, 0, 4)
                            .order(ByteOrder.LITTLE_ENDIAN).getInt();
                    System.out.println("uhid_event type=" + type + " bytes=" + n);
                    System.out.flush();
                }
            } catch (Exception e) {
                System.out.println("uhid_reader_done " + e);
            }
        });
        reader.setDaemon(true);
        reader.start();

        out.write(createEvent());
        out.flush();
        System.out.println("jarvis_uhid_mouse_created udp=127.0.0.1:" + UDP_PORT);
        System.out.flush();

        DatagramSocket socket = new DatagramSocket(
                UDP_PORT, InetAddress.getByName("127.0.0.1"));
        byte[] packet = new byte[secretBytes.length + 1 + 4];
        while (true) {
            DatagramPacket p = new DatagramPacket(packet, packet.length);
            socket.receive(p);
            if (p.getLength() != packet.length) continue;
            int diff = packet[secretBytes.length] ^ ':';
            for (int i = 0; i < secretBytes.length; i++) {
                diff |= packet[i] ^ secretBytes[i];
            }
            if (diff != 0) continue;
            byte[] report = new byte[4];
            System.arraycopy(packet, secretBytes.length + 1, report, 0, 4);
            if (report[2] == 0x7f) break;
            out.write(inputEvent(report));
            out.flush();
        }
        ByteBuffer destroy = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN).putInt(UHID_DESTROY);
        out.write(destroy.array());
        out.flush();
        socket.close();
        out.close();
        in.close();
        System.out.println("jarvis_uhid_mouse_destroyed");
    }

    private static byte[] createEvent() {
        ByteBuffer b = ByteBuffer.allocate(4380).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(UHID_CREATE2);
        putPadded(b, "Jarvis Laser Mouse", 128);
        putPadded(b, "jarvis-laser", 64);
        putPadded(b, "jarvis-laser-1", 64);
        b.putShort((short) REPORT_DESCRIPTOR.length);
        b.putShort((short) BUS_USB);
        b.putInt(0x1209);
        b.putInt(0x4a4c);
        b.putInt(1);
        b.putInt(0);
        b.put(REPORT_DESCRIPTOR);
        return b.array();
    }

    private static byte[] inputEvent(byte[] report) {
        ByteBuffer b = ByteBuffer.allocate(4 + 2 + 4096)
                .order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(UHID_INPUT2);
        b.putShort((short) 4);
        b.put(report, 0, 4);
        return b.array();
    }

    private static void putPadded(ByteBuffer b, String value, int size) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        b.put(bytes, 0, Math.min(bytes.length, size - 1));
        for (int i = Math.min(bytes.length, size - 1); i < size; i++) {
            b.put((byte) 0);
        }
    }
}
