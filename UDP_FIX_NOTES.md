# UDP receive fix (Forza Horizon 6 Data Out)

Files in this zip (paste over the repo, same paths):

- app/src/main/java/com/driftmode/telemetry/ForzaPacket.kt      lenient parser (any length >= 52 bytes, NaN -> 0, Horizon/Motorsport layout auto-detect)
- app/src/main/java/com/driftmode/telemetry/TelemetryReceiver.kt  also listens on common extra ports, separates self-test packets from real ones, hex dump of last packet
- app/src/main/java/com/driftmode/ui/AssistPanels.kt             debug screen shows real (external) datagrams, sender, port, first bytes
- app/src/main/java/com/driftmode/ui/DriftOverlayScreen.kt       status chip no longer says BAD PACKET because of self-test packets
- app/src/test/java/com/driftmode/telemetry/ForzaPacketTest.kt    tests updated for the lenient parser + new receiver tests

Why: in the debug screenshots every datagram counted was the app's own self-test (sender 127.0.0.1).
Nothing from the Xbox had reached the socket, so packet size was never the problem.

Switch for the extra listening ports: TelemetryReceiver.listenOnExtraPorts (default true).
