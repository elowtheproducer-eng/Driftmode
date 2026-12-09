# Hotspot UDP: everything added in this round

Code
- NetInfo: more hotspot interface names (ap_br_*, wigig), subnet broadcast address per interface, and a
  fallback that probes the usual hotspot gateway addresses (an address only binds if the phone owns it) in
  case Android hides the hotspot interface from the app.
- TelemetryReceiver.restart(): closes and re-binds every socket.
- DriftActivity: a watcher restarts the listener whenever the phone's addresses change (hotspot toggled or
  re-addressed) and holds a Wi-Fi multicast lock while the session runs.
- MainActivity: asks for missing runtime permissions on every launch (NEARBY_WIFI_DEVICES on Android 13+),
  then, once per install, asks to be exempt from battery optimisation.
- Setup card: shows the broadcast address as an alternative Data Out IP; Debug screen: "Copy report" button.

On the phone / Xbox (nothing in code can do these)
1. Xbox: Settings > General > Network settings > Advanced settings. Gateway must equal the app's Phone IP.
2. Forza only sends while you are actively driving (not in menus or paused). Data Out must be On.
3. Turn off Data Saver, Battery Saver and any VPN on the phone while testing.
4. Hotspot settings: turn off "auto turn off hotspot" / "turn off when no devices"; keep the hotspot on 2.4 GHz
   ("maximize compatibility") if the Xbox connects unreliably.
5. Open the app's Debug screen, tap "Copy report" and send it if packets still do not arrive.
