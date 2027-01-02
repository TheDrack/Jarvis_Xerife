import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
/** Shell helper: loopback UDP 18769. PAIR_CONFIRM injects DPAD_CENTER
 * only while TvSettings BluetoothPairingDialog is the resumed activity,
 * so it can never pause YouTube. PING replies PONG. EXIT stops it. */
public final class JarvisPairHelper {
  static String sh(String... cmd) {
    try {
      Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      InputStream in = p.getInputStream(); byte[] buf = new byte[4096]; int n;
      while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
      p.waitFor();
      return new String(b.toByteArray(), StandardCharsets.UTF_8);
    } catch (Exception e) { return "ERR " + e; }
  }
  static String top() {
    String out = sh("/system/bin/dumpsys", "activity", "activities");
    for (String line : out.split("\n"))
      if (line.contains("mResumedActivity")) return line.trim();
    return "";
  }
  public static void main(String[] args) throws Exception {
    DatagramSocket sock = new DatagramSocket(18769, InetAddress.getByName("127.0.0.1"));
    // Fila serial: comandos input nunca se sobrepoem nem reordenam.
    java.util.concurrent.ExecutorService queue =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    System.out.println("pair_helper listening 127.0.0.1:18769"); System.out.flush();
    byte[] buf = new byte[256];
    while (true) {
      DatagramPacket pkt = new DatagramPacket(buf, buf.length);
      sock.receive(pkt);
      String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
      if ("EXIT".equals(msg)) break;
      if ("PING".equals(msg)) {
        byte[] r = "PONG".getBytes(StandardCharsets.UTF_8);
        sock.send(new DatagramPacket(r, r.length, pkt.getAddress(), pkt.getPort()));
        continue;
      }
      if (msg.startsWith("KEY ") || msg.startsWith("TAP ")
          || msg.startsWith("SCROLL ") || msg.startsWith("TEXT ")) {
        final String m = msg;
        // ACK imediato ao aceitar/enfileirar, antes do processo input
        // terminar: o launcher nao pode cair na reserva e injetar de
        // novo enquanto este comando ainda esta executando.
        byte[] ack = "OK".getBytes(StandardCharsets.UTF_8);
        sock.send(new DatagramPacket(ack, ack.length,
            pkt.getAddress(), pkt.getPort()));
        queue.execute(() -> {
          String[] a = m.split(" ");
          try {
            if ("KEY".equals(a[0])) sh("/system/bin/input", "keyevent", a[1]);
            else if ("TAP".equals(a[0])) {
              if (a.length > 3 && "2".equals(a[3]))
                sh("/system/bin/input", "swipe", a[1], a[2], a[1], a[2], "600");
              else sh("/system/bin/input", "tap", a[1], a[2]);
            } else if ("SCROLL".equals(a[0])) {
              int y = Integer.parseInt(a[2]);
              int y2 = Math.max(0, Math.min(599, y - Integer.parseInt(a[3]) * 180));
              sh("/system/bin/input", "swipe", a[1], a[2], a[1],
                 String.valueOf(y2), "220");
            } else if ("TEXT".equals(a[0])) {
              String text = new String(java.util.Base64.getDecoder().decode(a[1]),
                  StandardCharsets.UTF_8);
              sh("/system/bin/input", "text", text.replace(" ", "%s"));
            }
          } catch (Exception e) { System.out.println("remote err " + e); }
        });
        continue;
      }
      if ("PAIR_CONFIRM".equals(msg)) {
        new Thread(() -> {
          for (int i = 0; i < 25; i++) {
            String t = top();
            System.out.println("pair_confirm top=" + t); System.out.flush();
            if (t.contains("BluetoothPairingDialog")) {
              String r = sh("/system/bin/input", "keyevent", "23");
              System.out.println("pair_confirm injected ok " + r); System.out.flush();
              return;
            }
            try { Thread.sleep(1000); } catch (Exception ignored) {}
          }
          System.out.println("pair_confirm timeout no dialog"); System.out.flush();
        }).start();
      }
    }
    sock.close();
  }
}
