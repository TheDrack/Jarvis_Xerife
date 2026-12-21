package com.thedrackjesus.jarvisremotehid;

/** JVM tests: hybrid pad = center drag + edge hold joystick. */
public final class HybridPadTest {
    static int checks;
    static void ok(boolean c, String name) {
        checks++;
        if (!c) throw new AssertionError("FAIL " + name);
    }
    public static void main(String[] a) {
        // Centro: arrastar relativo move ponteiro
        HybridPad p = new HybridPad();
        p.down(0.5, 0.5, 100, 100, 0);
        HybridPad.Event e = p.move(130, 110, 80);
        ok(e.kind == HybridPad.Kind.MOUSE && e.dx == 30 && e.dy == 10,
                "center drag");
        e = p.move(140, 115, 120);
        ok(e.kind == HybridPad.Kind.MOUSE && e.dx == 10, "drag delta");
        ok(p.up(140).kind == HybridPad.Kind.NONE, "release stops");

        // Toque curto: nada (sem OK no touchpad)
        p = new HybridPad(); p.down(0.5, 0.5, 0, 0, 0);
        ok(p.up(100).kind == HybridPad.Kind.NONE, "tap nothing");

        // Segurar borda direita: joystick contínuo acelerando
        p = new HybridPad(); p.down(0.95, 0.5, 190, 100, 0);
        ok(p.tick(50).kind == HybridPad.Kind.NONE, "hold not yet");
        p.tick(120); // engage
        ok(p.isHold(), "hold engaged");
        double d1 = p.tick(136).dx;
        double d2 = p.tick(600).dx; // dt grande nao: mede velocidade
        // velocidade cresce com tempo segurado
        HybridPad p2 = new HybridPad(); p2.down(0.95, 0.5, 190, 100, 0);
        p2.tick(120);
        double early = p2.tick(136).dx / 16.0;
        long t = 136;
        double late = 0;
        while (t < 1600) { t += 16; late = p2.tick(t).dx / 16.0; }
        ok(late > early * 1.5, "hold accelerates " + early + "->" + late);
        ok(d1 > 0, "hold moves right");

        // Borda mais longe = mais rápido que perto do limiar
        HybridPad near = new HybridPad(); near.down(0.82, 0.5, 164, 100, 0);
        near.tick(120); double vn = near.tick(136).dx;
        HybridPad far = new HybridPad(); far.down(0.99, 0.5, 198, 100, 0);
        far.tick(120); double vf = far.tick(136).dx;
        ok(vf > vn, "edge distance speed");

        // Direções: cima, diagonal
        p = new HybridPad(); p.down(0.5, 0.05, 100, 10, 0); p.tick(120);
        e = p.tick(136);
        ok(e.dy < 0 && Math.abs(e.dx) < 0.01, "hold up");
        p = new HybridPad(); p.down(0.95, 0.95, 190, 190, 0); p.tick(120);
        e = p.tick(136);
        ok(e.dx > 0 && e.dy > 0, "hold diagonal");

        // Arrastar a partir da borda vence o hold (não vira joystick)
        p = new HybridPad(); p.down(0.95, 0.5, 190, 100, 0);
        e = p.move(160, 100, 60);
        ok(e.kind == HybridPad.Kind.MOUSE && e.dx == -30, "edge drag wins");
        ok(!p.isHold() && p.tick(300).kind == HybridPad.Kind.NONE,
                "drag no hold");

        // Centro segurado parado: nada
        p = new HybridPad(); p.down(0.5, 0.5, 100, 100, 0);
        ok(p.tick(1000).kind == HybridPad.Kind.NONE, "center hold nothing");

        // Soltou para: tick depois do up não move
        p = new HybridPad(); p.down(0.95, 0.5, 190, 100, 0); p.tick(120);
        p.tick(136); p.up(150);
        ok(p.tick(200).kind == HybridPad.Kind.NONE, "release stops hold");

        System.out.println("HybridPadTest OK " + checks + " checks");
    }
}
