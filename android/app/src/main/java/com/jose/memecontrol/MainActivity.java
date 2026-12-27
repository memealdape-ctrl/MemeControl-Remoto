package com.jose.memecontrol;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;

import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int BG = 0xFF071018, CARD = 0xFF10202E, CYAN = 0xFF00E5FF, TXT = 0xFFE8F6FF;
    private EditText ipField, portField, pinField, keyField;
    private TextView status, qualityBtn, modeBtn;
    private RemoteView remote;
    private FrameLayout root;
    private LinearLayout connectPane, leftBar, rightBar, keyRow;
    private ScrollView connectScroll;
    private volatile boolean streaming = false;
    private volatile String host = "", pin = "";
    private volatile int port = 8765;
    private int quality = 1; // 0 baja, 1 media, 2 alta
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private long lastMoveSent = 0;
    private volatile int streamGen = 0;
    private boolean autoKbNoticeShown = false;
    private volatile HttpURLConnection streamConn;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        SharedPreferences p = getSharedPreferences("memecontrol", MODE_PRIVATE);
        p.edit().remove("pin").apply(); // el PIN nunca se guarda
        quality = p.getInt("quality", 1);
        buildUi(p);
    }

    private TextView label(String s, float size, int color) {
        TextView t = new TextView(this); t.setText(s); t.setTextSize(size); t.setTextColor(color);
        t.setPadding(0, 14, 0, 4); return t;
    }
    private GradientDrawable glass(int fill, int stroke, float radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[]{fill, 0x3318D8FF});
        g.setCornerRadius(radius); g.setStroke(2, stroke); return g;
    }
    private EditText field(String hint, String value, int type) {
        EditText e = new EditText(this); e.setHint(hint); e.setText(value);
        e.setTextColor(TXT); e.setHintTextColor(0xFF7FA6B8); e.setTextSize(18);
        e.setInputType(type); e.setSingleLine(true);
        e.setBackground(glass(0xAA102A3D, 0x6600E5FF, 28)); e.setPadding(24, 18, 24, 18);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 4, 0, 8); e.setLayoutParams(lp); return e;
    }
    private Button button(String s, View.OnClickListener l) {
        Button btn = new Button(this); btn.setText(s); btn.setTextColor(BG);
        btn.setBackground(glass(0xDD00C8E8, 0xAAFFFFFF, 34)); btn.setTextSize(16); btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 10, 0, 4); btn.setLayoutParams(lp); return btn;
    }

    private void buildUi(SharedPreferences p) {
        root = new FrameLayout(this); root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xFF050B16,0xFF0A2438,0xFF160B2E}));
        remote = new RemoteView(this); remote.setVisibility(View.GONE);
        root.addView(remote, new FrameLayout.LayoutParams(-1, -1));

        connectScroll = new ScrollView(this); ScrollView scroll = connectScroll;
        connectPane = new LinearLayout(this); connectPane.setOrientation(LinearLayout.VERTICAL);
        connectPane.setPadding(48, 32, 48, 32); connectPane.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title = label("MemeControl", 32, CYAN); title.setGravity(Gravity.CENTER);
        connectPane.addView(title);
        TextView sub = label("Tu laptop en el celular · WiFi local · ligero", 15, TXT);
        sub.setGravity(Gravity.CENTER); connectPane.addView(sub);
        connectPane.addView(label("IP de la laptop (la muestra el programa en Ubuntu)", 14, TXT));
        ipField = field("192.168.1.10", p.getString("ip", ""),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        connectPane.addView(ipField);
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
        portField = field("Puerto", p.getString("port", "8765"), InputType.TYPE_CLASS_NUMBER);
        pinField = field("PIN", "", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinField.setSaveEnabled(false); // no recordar el PIN ni al rotar/restaurar
        if (android.os.Build.VERSION.SDK_INT >= 26)
            pinField.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, -2, 1);
        half.setMargins(0, 4, 8, 8); portField.setLayoutParams(half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, -2, 1);
        half2.setMargins(8, 4, 0, 8); pinField.setLayoutParams(half2);
        row.addView(portField); row.addView(pinField); connectPane.addView(row);
        qualityBtn = label("", 16, CYAN); qualityBtn.setGravity(Gravity.CENTER);
        qualityBtn.setPadding(20, 16, 20, 16); qualityBtn.setBackground(glass(0x99102A3D,0x6600E5FF,28));
        qualityBtn.setOnClickListener(v -> { quality = (quality + 1) % 3; updateQuality(); });
        connectPane.addView(qualityBtn); updateQuality();
        connectPane.addView(button("Buscar mi laptop en la red", v -> discover()));
        connectPane.addView(button("Conectar", v -> connect()));
        connectPane.addView(button("Cambiar PIN", v -> changePinDialog()));
        status = label("Primer uso: escribe el PIN que quieras y toca Conectar; queda creado.\nLa IP, puerto y calidad se recuerdan; el PIN no se guarda en el celular.\nMismo WiFi, sin internet, sin cuentas.", 15, TXT);
        connectPane.addView(status);
        scroll.addView(connectPane);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        buildSideBars();
        keyField = buildKeyField();
        keyRow = new LinearLayout(this); keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams kflp = new LinearLayout.LayoutParams(0, -2, 1);
        keyRow.addView(keyField, kflp);
        TextView sendBtn = new TextView(this); sendBtn.setText("Enviar");
        sendBtn.setTextColor(BG); sendBtn.setTextSize(16); sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setPadding(26, 20, 26, 20);
        sendBtn.setBackground(glass(0xDD00C8E8, 0xAAFFFFFF, 32));
        sendBtn.setOnClickListener(v -> sendTypedText());
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(-2, -2);
        sblp.setMargins(10, 0, 0, 0); keyRow.addView(sendBtn, sblp);
        keyRow.setVisibility(View.GONE);
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        klp.setMargins(92, 0, 92, 18); root.addView(keyRow, klp);
        setContentView(root);
    }

    private void updateQuality() {
        String[] names = {"Calidad: BAJA · 640px · menos RAM/datos (toca para cambiar)",
                          "Calidad: MEDIA · 960px · recomendada (toca para cambiar)",
                          "Calidad: ALTA · 1280px · más nítida (toca para cambiar)"};
        qualityBtn.setText(names[quality]);
    }

    private TextView barBtn(String s, View.OnClickListener l) {
        TextView t = new TextView(this); t.setText(s); t.setTextColor(TXT); t.setTextSize(12);
        t.setGravity(Gravity.CENTER); t.setPadding(6, 9, 6, 9); t.setMinWidth(70);
        t.setBackground(glass(0xB3122E42,0x7700E5FF,20)); t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(2, 2, 2, 2); t.setLayoutParams(lp); return t;
    }

    private EditText buildKeyField() {
        EditText e = new EditText(this);
        e.setHint("Escribe y toca Enviar…");
        e.setText("");
        e.setTextColor(TXT); e.setHintTextColor(0xFF9FD8EA); e.setTextSize(18);
        e.setBackground(glass(0xE6122E42, 0xAA00E5FF, 32));
        e.setPadding(30, 20, 30, 20); e.setSingleLine(false); e.setMaxLines(2);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        e.setFocusable(true); e.setFocusableInTouchMode(true);
        e.setOnEditorActionListener((v, action, ev) -> { sendTypedText(); return true; });
        return e;
    }

    /** Envía el texto a la laptop, borra el campo y cierra el teclado. */
    private void sendTypedText() {
        String text = keyField.getText().toString();
        if (!text.isEmpty()) sendText(text);
        keyField.setText("");
        hideKeyboard();
    }
    private void hideKeyboard() {
        keyRow.setVisibility(View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(keyField.getWindowToken(), 0);
        immersive();
    }

    private LinearLayout sideBar(int gravity) {
        ScrollView sv = new ScrollView(this);
        LinearLayout bar = new LinearLayout(this); bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding(4, 6, 4, 6);
        bar.setBackground(glass(0x8A0B1E30, 0x5500E5FF, 34));
        sv.addView(bar);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, gravity | Gravity.CENTER_VERTICAL);
        lp.setMargins(4, 12, 4, 12); root.addView(sv, lp);
        sv.setVisibility(View.GONE);
        if (gravity == Gravity.LEFT) leftBar = bar; else rightBar = bar;
        sv.setTag(bar);
        return bar;
    }
    private void setBarsVisible(boolean v) {
        ((View) leftBar.getParent()).setVisibility(v ? View.VISIBLE : View.GONE);
        ((View) rightBar.getParent()).setVisibility(v ? View.VISIBLE : View.GONE);
        if (!v) keyRow.setVisibility(View.GONE);
    }
    private void toggleKeyboard() {
        boolean show = keyRow.getVisibility() != View.VISIBLE;
        if (!show) { hideKeyboard(); return; }
        showKeyboard();
    }
    /** Abre el campo de escritura + teclado del celular. */
    private void showKeyboard() {
        if (keyRow.getVisibility() == View.VISIBLE) return;
        keyRow.setVisibility(View.VISIBLE);
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        keyField.post(() -> {
            keyField.requestFocus();
            keyField.setSelection(keyField.getText().length());
            imm.showSoftInput(keyField, InputMethodManager.SHOW_FORCED);
        });
    }

    private void buildSideBars() {
        LinearLayout left = sideBar(Gravity.LEFT);
        LinearLayout right = sideBar(Gravity.RIGHT);
        modeBtn = barBtn("Control", v -> {
            remote.viewMode = !remote.viewMode;
            modeBtn.setText(remote.viewMode ? "Mover\nvista" : "Control");
        });
        left.addView(modeBtn);
        left.addView(barBtn("⌨\nTeclado", v -> toggleKeyboard()));
        left.addView(barBtn("Click\nder.", v -> sendClick(3)));
        left.addView(barBtn("Rueda ↑", v -> sendScroll(1)));
        left.addView(barBtn("Rueda ↓", v -> sendScroll(-1)));
        left.addView(barBtn("Zoom 1:1", v -> remote.resetZoom()));
        left.addView(barBtn("Calidad", v -> cycleQuality()));
        left.addView(barBtn("Salir", v -> disconnect("Desconectado.")));
        right.addView(barBtn("Esc", v -> sendKey("Escape")));
        right.addView(barBtn("Tab", v -> sendKey("Tab")));
        right.addView(barBtn("Enter", v -> sendKey("Return")));
        right.addView(barBtn("Borrar", v -> sendKey("BackSpace")));
        right.addView(barBtn("Ctrl+C", v -> sendKey("ctrl+c")));
        right.addView(barBtn("Ctrl+V", v -> sendKey("ctrl+v")));
        right.addView(barBtn("Alt+Tab", v -> sendKey("alt+Tab")));
        right.addView(barBtn("Super", v -> sendKey("Super_L")));
        right.addView(barBtn("←", v -> sendKey("Left")));
        right.addView(barBtn("↑", v -> sendKey("Up")));
        right.addView(barBtn("↓", v -> sendKey("Down")));
        right.addView(barBtn("→", v -> sendKey("Right")));
    }

    private void cycleQuality() {
        quality = (quality + 1) % 3;
        updateQuality();
        getSharedPreferences("memecontrol", MODE_PRIVATE).edit().putInt("quality", quality).apply();
        String[] names = {"BAJA 640px", "MEDIA 960px", "ALTA 1280px"};
        toast("Calidad " + names[quality]);
        if (streaming) startStream(); // reconecta el video sin pedir PIN
    }

    private void setStatus(final String s) { runOnUiThread(() -> status.setText(s)); }
    private void toast(final String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private void discover() {
        setStatus("Buscando tu laptop en el WiFi…");
        io.execute(() -> {
            WifiManager.MulticastLock lock = null;
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                lock = wm.createMulticastLock("memecontrol"); lock.acquire();
                DatagramSocket sock = new DatagramSocket();
                sock.setBroadcast(true); sock.setSoTimeout(3000);
                byte[] msg = "MEMECONTROL_DISCOVER".getBytes(StandardCharsets.UTF_8);
                for (String target : new String[]{"255.255.255.255"}) {
                    sock.send(new DatagramPacket(msg, msg.length, InetAddress.getByName(target), 8766));
                }
                byte[] buf = new byte[512];
                DatagramPacket reply = new DatagramPacket(buf, buf.length);
                sock.receive(reply);
                String ip = reply.getAddress().getHostAddress();
                JSONObject o = new JSONObject(new String(reply.getData(), 0, reply.getLength(), StandardCharsets.UTF_8));
                runOnUiThread(() -> {
                    ipField.setText(ip);
                    portField.setText(String.valueOf(o.optInt("port", 8765)));
                    setStatus("Encontré tu laptop: " + o.optString("host", ip) + " (" + ip + ").\nEscribe tu PIN (primer uso: el que quieras crear) y toca Conectar.");
                });
                sock.close();
            } catch (Exception e) {
                setStatus("No encontré la laptop. Revisa: mismo WiFi, programa abierto en Ubuntu, y escribe la IP a mano.");
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
            }
        });
    }

    private String base() { return "http://" + host + ":" + port; }

    private void connect() {
        host = ipField.getText().toString().trim();
        pin = pinField.getText().toString().trim();
        try { port = Integer.parseInt(portField.getText().toString().trim()); }
        catch (Exception e) { port = 8765; }
        if (host.isEmpty() || pin.isEmpty()) { setStatus("Escribe la IP y tu PIN (primer uso: el que quieras crear, 4 a 12 dígitos)."); return; }
        getSharedPreferences("memecontrol", MODE_PRIVATE).edit()
                .putString("ip", host).putString("port", String.valueOf(port))
                .putInt("quality", quality).apply();
        setStatus("Conectando a " + host + "…");
        io.execute(() -> {
            try {
                // Primer uso: si el servidor aun no tiene PIN, se crea desde aqui.
                try {
                    HttpURLConnection ps = (HttpURLConnection) new URL(base() + "/pin-status").openConnection();
                    ps.setConnectTimeout(5000); ps.setReadTimeout(5000);
                    if (ps.getResponseCode() == 200) {
                        JSONObject st = new JSONObject(readAll(ps.getInputStream()));
                        if (!st.optBoolean("pin_set", true)) {
                            int sc = postJson("/set-pin", new JSONObject().put("new_pin", pin));
                            if (sc == 400) { setStatus("El PIN debe ser de 4 a 12 dígitos."); return; }
                            if (sc != 200 && sc != 409) { setStatus("No pude crear el PIN (error " + sc + ")."); return; }
                            if (sc == 200) toast("PIN creado. Ese es tu PIN desde ahora.");
                        }
                    }
                } catch (Exception ignored) { /* servidor viejo: seguir a /info */ }
                HttpURLConnection c = (HttpURLConnection) new URL(base() + "/info?pin=" + pin).openConnection();
                c.setConnectTimeout(5000); c.setReadTimeout(5000);
                int code = c.getResponseCode();
                if (code == 401) { setStatus("PIN incorrecto. Es el que creaste en el primer uso."); return; }
                if (code != 200) { setStatus("La laptop respondió error " + code + "."); return; }
                String body = readAll(c.getInputStream());
                JSONObject o = new JSONObject(body);
                runOnUiThread(() -> {
                    connectPane.setVisibility(View.GONE);
                    ((View) connectPane.getParent()).setVisibility(View.GONE);
                    remote.setVisibility(View.VISIBLE);
                    setBarsVisible(true);
                    immersive();
                    toast("Conectado a " + o.optString("host", host) + " · " + o.optString("session", "")
                            + " · control " + o.optString("control", ""));
                });
                startStream();
            } catch (Exception e) {
                setStatus("No pude conectar. Revisa IP, puerto, mismo WiFi y que el programa esté abierto en Ubuntu.");
            }
        });
    }


    private int postJson(String path, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setConnectTimeout(5000); c.setReadTimeout(5000);
        c.setRequestProperty("Content-Type", "application/json");
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
        int code = c.getResponseCode();
        try { readAll(code >= 400 ? c.getErrorStream() : c.getInputStream()); } catch (Exception ignored) {}
        return code;
    }

    private void changePinDialog() {
        host = ipField.getText().toString().trim();
        try { port = Integer.parseInt(portField.getText().toString().trim()); }
        catch (Exception e) { port = 8765; }
        if (host.isEmpty()) { setStatus("Primero escribe la IP o toca Buscar mi laptop."); return; }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL); box.setPadding(48, 24, 48, 8);
        int numPass = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        EditText cur = field("PIN actual", "", numPass);
        EditText nw = field("PIN nuevo (4 a 12 dígitos)", "", numPass);
        EditText nw2 = field("Repite el PIN nuevo", "", numPass);
        box.addView(cur); box.addView(nw); box.addView(nw2);
        new AlertDialog.Builder(this)
            .setTitle("Cambiar PIN")
            .setMessage("Se cambia directo en tu laptop, sin tocar código ni terminal.")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Cambiar", (d, w) -> {
                String current = cur.getText().toString().trim();
                String nuevo = nw.getText().toString().trim();
                if (!nuevo.equals(nw2.getText().toString().trim())) {
                    setStatus("El PIN nuevo no coincide al repetirlo."); return;
                }
                if (nuevo.length() < 4 || nuevo.length() > 12) {
                    setStatus("El PIN nuevo debe ser de 4 a 12 dígitos."); return;
                }
                setStatus("Cambiando PIN en tu laptop…");
                io.execute(() -> {
                    try {
                        int code = postJson("/change-pin",
                            new JSONObject().put("pin", current).put("new_pin", nuevo));
                        if (code == 200) {
                            pin = nuevo;
                            runOnUiThread(() -> pinField.setText(nuevo));
                            setStatus("PIN cambiado. Desde ahora entra con el nuevo.");
                        } else if (code == 401) setStatus("PIN actual incorrecto.");
                        else setStatus("No pude cambiar el PIN (error " + code + ").");
                    } catch (Exception e) {
                        setStatus("No pude conectar con la laptop para cambiar el PIN.");
                    }
                });
            }).show();
    }

    private String readAll(InputStream in) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(); String line;
        while ((line = r.readLine()) != null) sb.append(line);
        return sb.toString();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void startStream() {
        streaming = true;
        final int gen = ++streamGen;
        HttpURLConnection old = streamConn;
        if (old != null) old.disconnect();
        int[] widths = {640, 960, 1280}, qs = {42, 55, 68}, fpss = {8, 10, 12};
        io.execute(() -> {
            HttpURLConnection c = null;
            try {
                String url = base() + "/stream?pin=" + pin + "&w=" + widths[quality]
                        + "&q=" + qs[quality] + "&fps=" + fpss[quality];
                c = (HttpURLConnection) new URL(url).openConnection();
                streamConn = c;
                c.setConnectTimeout(5000); c.setReadTimeout(15000);
                if (c.getResponseCode() != 200) { if (gen == streamGen) disconnectUi("La laptop rechazó el video."); return; }
                BufferedInputStream in = new BufferedInputStream(c.getInputStream(), 65536);
                while (streaming && gen == streamGen) {
                    int len = readPartLength(in);
                    if (len <= 0) break;
                    byte[] jpg = new byte[len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(jpg, off, len - off);
                        if (n < 0) break;
                        off += n;
                    }
                    if (off < len) break;
                    in.read(); in.read(); // CRLF final
                    Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, len);
                    if (bmp != null) remote.setFrame(bmp);
                }
            } catch (Exception e) {
                if (streaming && gen == streamGen) disconnectUi("Se cortó la conexión con la laptop.");
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    /** Lee cabeceras de una parte multipart y devuelve Content-Length. */
    private int readPartLength(BufferedInputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        int len = -1, empty = 0;
        while (true) {
            int ch = in.read();
            if (ch < 0) return -1;
            if (ch == '\n') {
                String s = line.toString().trim(); line.setLength(0);
                if (s.isEmpty()) { if (++empty >= 1 && len > 0) return len; }
                else if (s.toLowerCase().startsWith("content-length:")) {
                    len = Integer.parseInt(s.substring(15).trim());
                }
            } else if (ch != '\r') line.append((char) ch);
        }
    }

    private void disconnectUi(final String msg) { runOnUiThread(() -> disconnect(msg)); }
    private void disconnect(String msg) {
        streaming = false;
        streamGen++;
        HttpURLConnection c = streamConn; if (c != null) c.disconnect();
        // El PIN se conserva solo en memoria mientras la app siga abierta:
        // reconectar o cambiar calidad no lo vuelve a pedir. Al cerrar la
        // app (proceso nuevo) el campo nace vacío y se pide otra vez.
        remote.setVisibility(View.GONE);
        setBarsVisible(false);
        ((View) connectPane.getParent()).setVisibility(View.VISIBLE);
        connectPane.setVisibility(View.VISIBLE);
        status.setText(msg);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    // ---------- envío de control ----------
    private void sendInput(final JSONObject ev) { sendInput(ev, null); }
    private interface InputReply { void onReply(JSONObject o); }
    private void sendInput(final JSONObject ev, final InputReply reply) {
        if (!streaming) return;
        io.execute(() -> {
            try {
                ev.put("pin", pin);
                HttpURLConnection c = (HttpURLConnection) new URL(base() + "/input").openConnection();
                c.setRequestMethod("POST"); c.setDoOutput(true);
                c.setConnectTimeout(3000); c.setReadTimeout(3000);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream out = c.getOutputStream();
                out.write(ev.toString().getBytes(StandardCharsets.UTF_8)); out.close();
                int code = c.getResponseCode();
                if (reply != null && code == 200)
                    reply.onReply(new JSONObject(readAll(c.getInputStream())));
                c.disconnect();
            } catch (Exception ignored) {}
        });
    }
    /** Tras tocar la pantalla: si quedo seleccionado un campo de texto en
     *  la laptop, abre el teclado solo. Si no es texto, no abre nada.
     *  Si el servidor no puede saberlo, avisa una vez y queda el boton. */
    void checkTextFocusAfterTap() {
        if (keyRow.getVisibility() == View.VISIBLE) return;
        try {
            JSONObject ev = new JSONObject(); ev.put("type", "textfocus");
            sendInput(ev, o -> runOnUiThread(() -> {
                if (!streaming) return;
                if (o.optBoolean("text_focus", false)) showKeyboard();
                else if (!o.optBoolean("known", false) && !autoKbNoticeShown) {
                    autoKbNoticeShown = true;
                    toast("Teclado automatico no disponible en esta sesion: usa el boton Teclado del costado.");
                }
            }));
        } catch (Exception ignored) {}
    }
    void sendPointer(String type, float nx, float ny, int button) {
        if (type.equals("move")) {
            long now = System.currentTimeMillis();
            if (now - lastMoveSent < 33) return;
            lastMoveSent = now;
        }
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type); ev.put("x", (int) (nx * 1000));
            ev.put("y", (int) (ny * 1000)); ev.put("button", button);
            sendInput(ev);
        } catch (Exception ignored) {}
    }
    private void sendClick(int button) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "click"); ev.put("x", remote.lastNx * 1000);
            ev.put("y", remote.lastNy * 1000); ev.put("button", button);
            sendInput(ev);
        } catch (Exception ignored) {}
    }
    private void sendScroll(int dir) {
        try { JSONObject ev = new JSONObject(); ev.put("type", "scroll"); ev.put("dir", dir); sendInput(ev); }
        catch (Exception ignored) {}
    }
    private void sendKey(String key) {
        try { JSONObject ev = new JSONObject(); ev.put("type", "key"); ev.put("key", key); sendInput(ev); }
        catch (Exception ignored) {}
    }
    private void sendText(String text) {
        try { JSONObject ev = new JSONObject(); ev.put("type", "text"); ev.put("text", text); sendInput(ev); }
        catch (Exception ignored) {}
    }

    @Override protected void onDestroy() { streaming = false; io.shutdownNow(); super.onDestroy(); }

    // ---------- vista remota ----------
    class RemoteView extends View {
        private Bitmap frame;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF dst = new RectF();
        boolean viewMode = false;
        float lastNx = 0.5f, lastNy = 0.5f;
        private float zoom = 1f, panX = 0, panY = 0;
        private float downX, downY, lastX, lastY, startDist;
        private long downTime;
        private boolean dragging = false, twoFinger = false;

        RemoteView(Context ctx) { super(ctx); setBackgroundColor(Color.BLACK); }

        void setFrame(Bitmap bmp) {
            Bitmap old = frame; frame = bmp;
            postInvalidate();
            if (old != null && old != bmp) old.recycle();
        }
        void resetZoom() { zoom = 1f; panX = 0; panY = 0; invalidate(); }

        private void computeDst() {
            if (frame == null) return;
            float scale = Math.min((float) getWidth() / frame.getWidth(),
                                   (float) getHeight() / frame.getHeight()) * zoom;
            float w = frame.getWidth() * scale, h = frame.getHeight() * scale;
            float left = (getWidth() - w) / 2 + panX, top = (getHeight() - h) / 2 + panY;
            dst.set(left, top, left + w, top + h);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (frame == null) {
                Paint p = new Paint(); p.setColor(TXT); p.setTextSize(42); p.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("Conectando con tu laptop…", getWidth() / 2f, getHeight() / 2f, p);
                return;
            }
            computeDst();
            canvas.drawBitmap(frame, null, dst, paint);
        }
        private float[] toNorm(float x, float y) {
            computeDst();
            float nx = (x - dst.left) / Math.max(1, dst.width());
            float ny = (y - dst.top) / Math.max(1, dst.height());
            return new float[]{Math.max(0, Math.min(1, nx)), Math.max(0, Math.min(1, ny))};
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (frame == null) return true;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = lastX = e.getX(); downY = lastY = e.getY();
                    downTime = System.currentTimeMillis(); dragging = false; twoFinger = false;
                    if (!viewMode) {
                        float[] n = toNorm(e.getX(), e.getY());
                        lastNx = n[0]; lastNy = n[1];
                        sendPointer("down", n[0], n[1], 1);
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    twoFinger = true;
                    if (e.getPointerCount() == 2) {
                        startDist = dist(e);
                        if (!viewMode) sendPointer("up", lastNx, lastNy, 1);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (twoFinger && e.getPointerCount() == 2) {
                        float d = dist(e);
                        if (startDist > 0) zoom = Math.max(1f, Math.min(4f, zoom * d / startDist));
                        startDist = d; invalidate(); return true;
                    }
                    if (viewMode) {
                        panX += e.getX() - lastX; panY += e.getY() - lastY;
                        lastX = e.getX(); lastY = e.getY(); invalidate(); return true;
                    }
                    if (Math.hypot(e.getX() - downX, e.getY() - downY) > 12) dragging = true;
                    float[] n = toNorm(e.getX(), e.getY());
                    lastNx = n[0]; lastNy = n[1];
                    sendPointer("move", n[0], n[1], 1);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!viewMode && !twoFinger) {
                        float[] u = toNorm(e.getX(), e.getY());
                        lastNx = u[0]; lastNy = u[1];
                        long held = System.currentTimeMillis() - downTime;
                        if (!dragging && held > 600) { // presión larga = click derecho
                            sendPointer("up", u[0], u[1], 1);
                            sendPointer("click", u[0], u[1], 3);
                        } else {
                            sendPointer("up", u[0], u[1], 1);
                            checkTextFocusAfterTap();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (!viewMode) sendPointer("up", lastNx, lastNy, 1);
                    return true;
            }
            return true;
        }
        private float dist(MotionEvent e) {
            return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
        }
    }
}
