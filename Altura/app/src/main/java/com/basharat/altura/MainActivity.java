package com.basharat.altura;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Altura — Altitude and Weather.
 * Developed by Basharat Ahmad Hassan.
 *
 * Reads the phone's own GPS chip and sensors (works with no internet) and hands the
 * readings to the app screen (assets/index.html). Internet is used only for weather.
 */
public class MainActivity extends Activity implements SensorEventListener, LocationListener {

    private static final int REQ_LOC = 7;

    private WebView web;
    private LocationManager lm;
    private SensorManager sm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();

    private Sensor sPressure, sRotation, sTemp, sHum;
    private float pressure = Float.NaN, heading = Float.NaN, ambTemp = Float.NaN, humidity = Float.NaN;
    private long lastSensorPush = 0;
    private final float[] rotM = new float[9], orient = new float[3];
    private float declination = 0f;

    private volatile double nmeaMsl = Double.NaN, nmeaSep = Double.NaN;
    private volatile long nmeaTime = 0;
    private volatile int satsUsed = -1, satsVisible = -1;
    private boolean listening = false;

    private Object gnssCb, nmeaCb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sm != null) {
            sPressure = sm.getDefaultSensor(Sensor.TYPE_PRESSURE);
            sRotation = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            sTemp = sm.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE);
            sHum = sm.getDefaultSensor(Sensor.TYPE_RELATIVE_HUMIDITY);
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setBackgroundColor(0xFF0A1226);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { sendStatus(); }
        });
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        if (!hasPerm()) {
            if (Build.VERSION.SDK_INT >= 23)
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
        }
    }

    private boolean hasPerm() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_LOC) { startListening(); sendStatus(); }
    }

    @Override protected void onResume() { super.onResume(); web.onResume(); startListening(); sendStatus(); }
    @Override protected void onPause() { stopListening(); web.onPause(); super.onPause(); }
    @Override protected void onDestroy() { stopListening(); io.shutdownNow(); super.onDestroy(); }
    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }

    // ---------- sensors and GPS ----------

    private void startListening() {
        if (listening) return;
        listening = true;
        if (sm != null) {
            if (sPressure != null) sm.registerListener(this, sPressure, SensorManager.SENSOR_DELAY_GAME);
            if (sRotation != null) sm.registerListener(this, sRotation, SensorManager.SENSOR_DELAY_UI);
            if (sTemp != null) sm.registerListener(this, sTemp, SensorManager.SENSOR_DELAY_NORMAL);
            if (sHum != null) sm.registerListener(this, sHum, SensorManager.SENSOR_DELAY_NORMAL);
        }
        if (!hasPerm() || lm == null) return;
        try {
            if (lm.getAllProviders().contains(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            if (lm.getAllProviders().contains(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 0, this, Looper.getMainLooper());
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null && lm.getAllProviders().contains(LocationManager.NETWORK_PROVIDER))
                last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null) onLocationChanged(last);
            if (Build.VERSION.SDK_INT >= 24) startGnss();
        } catch (SecurityException ignored) { }
    }

    private void startGnss() {
        try {
            GnssStatus.Callback cb = new GnssStatus.Callback() {
                @Override public void onSatelliteStatusChanged(GnssStatus st) {
                    int used = 0, n = st.getSatelliteCount();
                    for (int i = 0; i < n; i++) if (st.usedInFix(i)) used++;
                    satsUsed = used; satsVisible = n;
                }
                @Override public void onStopped() { satsUsed = 0; }
            };
            lm.registerGnssStatusCallback(cb, ui);
            gnssCb = cb;
            OnNmeaMessageListener nl = (msg, ts) -> parseNmea(msg);
            lm.addNmeaListener(nl, ui);
            nmeaCb = nl;
        } catch (SecurityException ignored) { }
    }

    /** GGA sentences carry altitude above mean sea level straight from the GPS chip. */
    private void parseNmea(String msg) {
        if (msg == null || msg.length() < 7 || msg.charAt(0) != '$' || !msg.startsWith("GGA", 3)) return;
        String[] f = msg.split(",");
        if (f.length < 12) return;
        try {
            if (f[6].isEmpty() || f[6].equals("0") || f[9].isEmpty()) return;
            nmeaMsl = Double.parseDouble(f[9]);
            nmeaSep = f[11].isEmpty() ? Double.NaN : Double.parseDouble(f[11]);
            nmeaTime = System.currentTimeMillis();
        } catch (NumberFormatException ignored) { }
    }

    private void stopListening() {
        if (!listening) return;
        listening = false;
        if (sm != null) sm.unregisterListener(this);
        if (lm != null) {
            try {
                lm.removeUpdates(this);
                if (Build.VERSION.SDK_INT >= 24) {
                    if (gnssCb != null) lm.unregisterGnssStatusCallback((GnssStatus.Callback) gnssCb);
                    if (nmeaCb != null) lm.removeNmeaListener((OnNmeaMessageListener) nmeaCb);
                }
            } catch (Exception ignored) { }
        }
    }

    @Override
    public void onLocationChanged(Location loc) {
        final Location l = new Location(loc);
        io.execute(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("lat", l.getLatitude());
                o.put("lon", l.getLongitude());
                o.put("hacc", l.hasAccuracy() ? l.getAccuracy() : JSONObject.NULL);
                o.put("provider", l.getProvider());
                o.put("time", l.getTime());
                o.put("speed", l.hasSpeed() ? l.getSpeed() : JSONObject.NULL);
                o.put("bearing", l.hasBearing() ? l.getBearing() : JSONObject.NULL);
                Double ell = l.hasAltitude() ? l.getAltitude() : null;
                o.put("ell", ell != null ? ell : JSONObject.NULL);
                Float vacc = null;
                if (Build.VERSION.SDK_INT >= 26 && l.hasVerticalAccuracy()) vacc = l.getVerticalAccuracyMeters();
                o.put("vacc", vacc != null ? vacc : JSONObject.NULL);

                double msl = Double.NaN; String src = "";
                boolean gps = LocationManager.GPS_PROVIDER.equals(l.getProvider());
                if (Build.VERSION.SDK_INT >= 34 && ell != null) {
                    try {
                        if (!l.hasMslAltitude()) new android.location.altitude.AltitudeConverter().addMslAltitudeToLocation(MainActivity.this, l);
                        if (l.hasMslAltitude()) {
                            msl = l.getMslAltitudeMeters(); src = "Android geoid model";
                            if (l.hasMslAltitudeAccuracy()) o.put("vacc", l.getMslAltitudeAccuracyMeters());
                        }
                    } catch (Throwable ignored) { }
                }
                if (Double.isNaN(msl) && gps && !Double.isNaN(nmeaMsl) && System.currentTimeMillis() - nmeaTime < 5000) {
                    msl = nmeaMsl; src = "GPS chip (NMEA)";
                }
                if (Double.isNaN(msl) && gps && ell != null && !Double.isNaN(nmeaSep)) {
                    msl = ell - nmeaSep; src = "GPS + geoid";
                }
                o.put("msl", Double.isNaN(msl) ? JSONObject.NULL : msl);
                o.put("mslSrc", src);
                o.put("sats", satsUsed);
                o.put("satsView", satsVisible);
                if (ell != null) {
                    declination = new GeomagneticField((float) l.getLatitude(), (float) l.getLongitude(),
                            ell.floatValue(), System.currentTimeMillis()).getDeclination();
                }
                send("loc", o);
            } catch (Exception ignored) { }
        });
    }

    @Override public void onProviderEnabled(String p) { sendStatus(); }
    @Override public void onProviderDisabled(String p) { sendStatus(); }
    @Override public void onStatusChanged(String p, int s, Bundle b) { }

    @Override
    public void onSensorChanged(SensorEvent e) {
        int t = e.sensor.getType();
        if (t == Sensor.TYPE_PRESSURE) pressure = e.values[0];
        else if (t == Sensor.TYPE_AMBIENT_TEMPERATURE) ambTemp = e.values[0];
        else if (t == Sensor.TYPE_RELATIVE_HUMIDITY) humidity = e.values[0];
        else if (t == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotM, e.values);
            SensorManager.getOrientation(rotM, orient);
            float az = (float) Math.toDegrees(orient[0]) + declination;
            heading = (az + 360f) % 360f;
        }
        long now = System.currentTimeMillis();
        if (now - lastSensorPush < 100) return;
        lastSensorPush = now;
        try {
            JSONObject o = new JSONObject();
            o.put("p", Float.isNaN(pressure) ? JSONObject.NULL : pressure);
            o.put("hdg", Float.isNaN(heading) ? JSONObject.NULL : heading);
            o.put("t", Float.isNaN(ambTemp) ? JSONObject.NULL : ambTemp);
            o.put("h", Float.isNaN(humidity) ? JSONObject.NULL : humidity);
            o.put("sats", satsUsed);
            o.put("satsView", satsVisible);
            send("sens", o);
        } catch (Exception ignored) { }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    // ---------- talking to the screen ----------

    private void send(String type, JSONObject o) {
        try { o.put("type", type); } catch (Exception ignored) { }
        final String js = "window.onNative&&window.onNative(" + o.toString() + ")";
        ui.post(() -> web.evaluateJavascript(js, null));
    }

    private void sendStatus() {
        try {
            JSONObject o = new JSONObject();
            o.put("perm", hasPerm());
            boolean gpsOn = false;
            try { gpsOn = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) { }
            o.put("gpsOn", gpsOn);
            o.put("baro", sPressure != null);
            o.put("compass", sRotation != null);
            o.put("temp", sTemp != null);
            o.put("hum", sHum != null);
            o.put("online", isOnline());
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            send("status", o);
        } catch (Exception ignored) { }
    }

    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) { return false; }
    }

    class Bridge {
        @JavascriptInterface public void status() { sendStatus(); }

        @JavascriptInterface public void requestPermission() {
            ui.post(() -> {
                if (Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            });
        }

        @JavascriptInterface public void openLocationSettings() {
            ui.post(() -> {
                try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface public void fetch(final String id, final String url) {
            io.execute(() -> {
                JSONObject o = new JSONObject();
                HttpURLConnection c = null;
                try {
                    o.put("id", id);
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(12000);
                    c.setReadTimeout(15000);
                    c.setRequestProperty("User-Agent", "Altura/1.0 (Android)");
                    int code = c.getResponseCode();
                    BufferedReader r = new BufferedReader(new InputStreamReader(
                            code < 400 ? c.getInputStream() : c.getErrorStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    o.put("ok", code < 400);
                    o.put("body", sb.toString());
                } catch (Exception e) {
                    try { o.put("ok", false); o.put("body", ""); } catch (Exception ignored) { }
                } finally { if (c != null) c.disconnect(); }
                send("fetch", o);
            });
        }

        @JavascriptInterface public void geocode(final String id, final double lat, final double lon) {
            io.execute(() -> {
                JSONObject o = new JSONObject();
                try {
                    o.put("id", id);
                    o.put("ok", false);
                    if (Geocoder.isPresent()) {
                        @SuppressWarnings("deprecation")
                        List<Address> a = new Geocoder(MainActivity.this, Locale.ENGLISH).getFromLocation(lat, lon, 1);
                        if (a != null && !a.isEmpty()) {
                            Address ad = a.get(0);
                            o.put("ok", true);
                            o.put("place", ad.getLocality() != null ? ad.getLocality()
                                    : ad.getSubLocality() != null ? ad.getSubLocality() : ad.getFeatureName());
                            o.put("district", ad.getSubAdminArea());
                            o.put("region", ad.getAdminArea());
                            o.put("country", ad.getCountryName());
                        }
                    }
                } catch (Exception ignored) { }
                send("geo", o);
            });
        }
    }
}
