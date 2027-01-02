package com.thedrack.jarvismobile.remote;

import org.junit.Test;

/**
 * Paridade da pagina colada do Remote (31/12/2026): roda os mesmos
 * testes main() do app Remote antigo contra as classes coladas no
 * Mobile. Se uma classe divergir, o teste dela quebra aqui.
 */
public final class RemotePortedParityTest {
    @Test public void appShortcutsTest() throws Exception { AppShortcutsTest.main(new String[0]); }
    @Test public void cornerIconGeometryTest() throws Exception { CornerIconGeometryTest.main(new String[0]); }
    @Test public void connectFlowTest() throws Exception { ConnectFlowTest.main(new String[0]); }
    @Test public void connectLinkTest() throws Exception { ConnectLinkTest.main(new String[0]); }
    @Test public void diagTest() throws Exception { DiagTest.main(new String[0]); }
    @Test public void discoveryTest() throws Exception { DiscoveryTest.main(new String[0]); }
    @Test public void fallbackRouterTest() throws Exception { FallbackRouterTest.main(new String[0]); }
    @Test public void hidCommandQueueTest() throws Exception { HidCommandQueueTest.main(new String[0]); }
    @Test public void hybridPadTest() throws Exception { HybridPadTest.main(new String[0]); }
    @Test public void laserMathTest() throws Exception { LaserMathTest.main(new String[0]); }
    @Test public void qrPayloadTest() throws Exception { QrPayloadTest.main(new String[0]); }
    @Test public void remoteDevicePairingTest() throws Exception { RemoteDevicePairingTest.main(new String[0]); }
    @Test public void remoteUpdateTest() throws Exception { RemoteUpdateTest.main(new String[0]); }
    @Test public void tutorialTest() throws Exception { TutorialTest.main(new String[0]); }
    @Test public void usageLogTest() throws Exception { UsageLogTest.main(new String[0]); }
    @Test public void voiceActionsTest() throws Exception { VoiceActionsTest.main(new String[0]); }
    @Test public void voiceAgentTest() throws Exception { VoiceAgentTest.main(new String[0]); }
    @Test public void voiceCommandParserTest() throws Exception { VoiceCommandParserTest.main(new String[0]); }
    @Test public void voiceHistoryTest() throws Exception { VoiceHistoryTest.main(new String[0]); }
    @Test public void voiceSpeechTest() throws Exception { VoiceSpeechTest.main(new String[0]); }
    @Test public void voiceStateTest() throws Exception { VoiceStateTest.main(new String[0]); }
    @Test public void unifiedVoiceTest() throws Exception { UnifiedVoiceTest.main(new String[0]); }
}
