package com.euroaluminio.reproductor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaMetadataRetriever;
import android.media.audiofx.Equalizer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.content.ComponentName;
import android.media.audiofx.Visualizer;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.net.HttpURLConnection;
import javax.net.ssl.HttpsURLConnection;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;

public class MainActivity extends Activity {
    // version de la app del radio (se muestra en el control del celular). Subirla con cada entrega.
    static final String VERSION_RADIO = "v261";
    // true en el CELULAR (Android 6 o mas nuevo); el radio del carro es Android 4.2 -> false
    static boolean esCelular = false;
    // MODO DE LA APP: true = control remoto del radio del carro; false = radio normal (pone su propia musica)
    static boolean modoControl = false;

    static MainActivity activo;
    private ComponentName mbCn;

    static class Song {
        long id, albumId, fecha;
        String title, artist, album, path;
        int dur;
        String buscable;      // texto ya normalizado (sin tildes) para buscar RAPIDO
        String buscableJunto; // igual pero sin espacios
    }

    static class Carpeta {
        String name, path;
        boolean esLista = false;
        ArrayList<Song> songs = new ArrayList<Song>();
    }

    private final ArrayList<Song> songs = new ArrayList<Song>();     // lista que SUENA (activa)
    private final ArrayList<Integer> order = new ArrayList<Integer>();
    private int posEnOrden = -1;

    private final ArrayList<Carpeta> carpetas = new ArrayList<Carpeta>();  // todas las carpetas con música
    private ArrayList<Song> cancionesCarpeta = new ArrayList<Song>();       // canciones de la carpeta abierta
    private int modo = 0;                 // 0 = ver carpetas, 1 = ver canciones de una carpeta
    private Carpeta carpetaAbierta = null;

    private MediaPlayer mp;
    private Equalizer eq;
    private AudioManager am;
    private AudioManager.OnAudioFocusChangeListener focoListener = new AudioManager.OnAudioFocusChangeListener() {
        public void onAudioFocusChange(int f) {
            try {
                if (f == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || f == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    // Interrupción TEMPORAL (ej. cámara de reversa): bajar a 50% pero SEGUIR sonando (no pausar, no reiniciar)
                    if (mp != null && prepared) { try { mp.setVolume(0.5f, 0.5f); } catch (Exception e) {} }
                } else if (f == AudioManager.AUDIOFOCUS_GAIN) {
                    // Recuperamos el audio: volver al volumen normal
                    if (mp != null && prepared) { try { mp.setVolume(1f, 1f); } catch (Exception e) {} }
                } else if (f == AudioManager.AUDIOFOCUS_LOSS) {
                    // Pérdida permanente (otra app tomó el audio): sí pausar
                    if (mp != null && prepared && mp.isPlaying()) { mp.pause(); pintarPlay(false); }
                }
            } catch (Exception e) {}
        }
    };
    // Instala Conscrypt (TLS moderno con BoringSSL, como Chrome/Poweramp) como proveedor #1.
    // Así el radio viejo puede hacer el saludo de seguridad con servidores actuales (Apple/Deezer).
    private void instalarConscrypt() {
        try {
            java.security.Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1);
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLSv1.2");
            sc.init(null, null, null);
            conscryptFactory = sc.getSocketFactory();
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(conscryptFactory);
            conscryptOk = true;
        } catch (Throwable t) { conscryptOk = false; }
    }
    private boolean conscryptOk = false;
    private javax.net.ssl.SSLSocketFactory conscryptFactory = null;

    // Detecta si el radio está en mute/silencio (por hardware o volumen en 0)
    private boolean estaEnMute() {
        try {
            java.lang.reflect.Method m = AudioManager.class.getMethod("isStreamMute", int.class);
            Object r = m.invoke(am, AudioManager.STREAM_MUSIC);
            if (r instanceof Boolean && ((Boolean) r).booleanValue()) return true;
        } catch (Exception e) {}
        try { if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) return true; } catch (Exception e) {}
        return false;
    }
    // ---- Recibir canciones del celular por WiFi ----
    private ServidorWifi servidor;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private android.os.PowerManager.WakeLock wakeWifi;
    private void soltarCandadosWifi() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception e) {}
        try { if (wakeWifi != null && wakeWifi.isHeld()) wakeWifi.release(); } catch (Exception e) {}
        wifiLock = null; wakeWifi = null;
    }
    private void tomarCandadosWifi() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                int modo = android.net.wifi.WifiManager.WIFI_MODE_FULL;
                try { modo = android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF; } catch (Throwable t) {}
                wifiLock = wm.createWifiLock(modo, "SonidoJFV:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();   // mantiene el WiFi despierto aunque manejes o se apague la pantalla
            }
        } catch (Exception e) {}
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            wakeWifi = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SonidoJFV:wifisrv");
            wakeWifi.setReferenceCounted(false);
            wakeWifi.acquire();
        } catch (Exception e) {}
    }
    // Abre la pagina OFICIAL de YouTube en el navegador del radio (legal, sin apps raras)
    private void abrirYouTube() {
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://m.youtube.com"));
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Exception e) {
            Toast.makeText(this, "Este radio no tiene navegador para abrir YouTube", Toast.LENGTH_LONG).show();
        }
    }
    // Enciende el servidor del celular sin mostrar nada (sirve para encender solo al abrir la app)
    private boolean iniciarServidorWifi() {
        if (servidor != null && servidor.activo()) return true;
        try {
            servidor = new ServidorWifi(crearCallbackWifi());
            servidor.setControl(crearControlRemoto());   // control desde el celular
            servidor.iniciar();
            tomarCandadosWifi();   // mantener WiFi despierto
            pintarEstadoWifi();
            return true;
        } catch (Exception e) {
            servidor = null;
            soltarCandadosWifi();
            pintarEstadoWifi();
            return false;
        }
    }
    private void apagarServidorWifi() {
        restaurarVolumen("Control apagado");
        try { if (servidor != null) servidor.detener(); } catch (Exception e) {}
        servidor = null;
        soltarCandadosWifi();
        pintarEstadoWifi();
    }
    private boolean pintandoWifi = false;
    private void pintarEstadoWifi() {
        try { pintarBotonControl(); } catch (Throwable t) {}
        try {
            TextView tv = (TextView) findViewById(R.id.txtWifiDir);
            TextView te = (TextView) findViewById(R.id.txtWifiEstado);
            TextView ic = (TextView) findViewById(R.id.icoWifiEstado);
            android.widget.CompoundButton sw = (android.widget.CompoundButton) findViewById(R.id.swWifi);
            if (tv == null) return;
            boolean on = servidor != null && servidor.activo();
            pintandoWifi = true; try { if (sw != null) sw.setChecked(on); } finally { pintandoWifi = false; }
            if (te != null) te.setText(on ? "Control WiFi encendido" : "Control WiFi apagado");
            if (ic != null) ic.setTextColor(on ? 0xFF4ECB7A : 0xFF6A6A78);
            if (!on) { tv.setText("Enciéndelo para conectar el celular"); return; }
            String ip = ipWifi();
            if (ip == null) { tv.setText("Conecta el radio al hotspot del celular"); return; }
            boolean cel = System.currentTimeMillis() - ultimoContactoCel < 15000;
            tv.setText(ip + "  ·  " + (cel ? "celular conectado" : "ningún celular conectado"));
            try { ((TextView) findViewById(R.id.txtFilaWifi)).setText("Encendido · " + (cel ? "celular enlazado" : "esperando celular")); } catch (Throwable x) {}
        } catch (Exception e) {}
    }
    // Muestra UN solo QR grande: el del control (navegador) o el de instalar la app (Android)
    private void mostrarQrUnico(boolean instalar) {
        if (!iniciarServidorWifi()) { Toast.makeText(this, "No se pudo encender el control", Toast.LENGTH_LONG).show(); return; }
        String ip = ipWifi();
        if (ip == null) { mensaje("Sin WiFi", "El radio todavía no está conectado a una red WiFi. Prende el hotspot del celular, conecta el radio a esa red y vuelve a tocar el botón."); return; }
        String url = "http://" + ip + ":" + servidor.puerto + (instalar ? "/instalar" : "");
        float dens = getResources().getDisplayMetrics().density;
        LinearLayout ly = new LinearLayout(this); ly.setOrientation(LinearLayout.HORIZONTAL); ly.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (16 * dens); ly.setPadding(pad, pad, pad, pad);
        ImageView iv = new ImageView(this); Bitmap qr = generarQR(url, 500); if (qr != null) iv.setImageBitmap(qr);
        int qs = (int) (210 * dens); ly.addView(iv, new LinearLayout.LayoutParams(qs, qs));
        LinearLayout tx = new LinearLayout(this); tx.setOrientation(LinearLayout.VERTICAL); tx.setPadding(pad, 0, 0, 0);
        TextView t1 = new TextView(this); t1.setTextColor(0xFFF4F4F8); t1.setTextSize(15);
        t1.setText(instalar ? "Escanéalo con la cámara del celular Android.\n\nEl radio le pasa la app por WiFi. Tocas Instalar y listo: después, cada vez que la abras, se conecta sola.\n\nEn iPhone este QR abre el control."
                            : "Escanéalo con la cámara del celular (Android o iPhone).\n\nSe abre el control en el navegador: cambias canciones, volumen y envías música.");
        TextView t2 = new TextView(this); t2.setTextColor(accent); t2.setTextSize(17); t2.setTypeface(null, android.graphics.Typeface.BOLD); t2.setPadding(0, (int) (12 * dens), 0, 0);
        t2.setText(url);
        tx.addView(t1); tx.addView(t2);
        ly.addView(tx, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        new AlertDialog.Builder(this).setTitle(instalar ? "Instalar la app en el celular" : "Control remoto")
            .setView(ly).setPositiveButton("Listo", null).show();
        pintarEstadoWifi();
    }

    // =====================================================================
    // ===== MODO CELULAR: pantalla vertical + vinculo con el radio =========
    // =====================================================================
    private int dpx(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
    private static final int PERMISOS_CEL = 77;

    // Acomoda la pantalla (hecha para el radio horizontal) al celular vertical. En el radio NO se llama.
    private void adaptarCelular() {
        try { setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT); } catch (Throwable t) {}
        try { getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } catch (Throwable t) {}   // el celular si se puede apagar
        // Panel de abajo: info arriba (nombre + botones) y controles grandes centrados debajo
        try {
            LinearLayout fila = (LinearLayout) findViewById(R.id.filaPanel);
            LinearLayout ctl = (LinearLayout) findViewById(R.id.panelCtl);
            View info = findViewById(R.id.panelInfo);
            fila.setOrientation(LinearLayout.VERTICAL);
            fila.removeView(info); fila.addView(info, 0);
            info.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams lc = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lc.topMargin = dpx(10); lc.bottomMargin = dpx(18);
            ctl.setLayoutParams(lc); ctl.setGravity(Gravity.CENTER);
            btnPlay.getLayoutParams().width = dpx(70); btnPlay.getLayoutParams().height = dpx(70);
            btnPrev.getLayoutParams().width = dpx(60); btnPrev.getLayoutParams().height = dpx(60);
            btnNext.getLayoutParams().width = dpx(60); btnNext.getLayoutParams().height = dpx(60);
            ((LinearLayout.LayoutParams) btnPrev.getLayoutParams()).leftMargin = dpx(10);
            ((LinearLayout.LayoutParams) btnNext.getLayoutParams()).rightMargin = dpx(10);
            txtTitle.setTextSize(19); txtArtist.setTextSize(14);
            ctl.requestLayout();
        } catch (Throwable t) {}
        if (!modoControl) pedirPermisosCelular();   // en modo radio lee la musica del telefono
    }
    // Muestra/oculta lo que corresponde a cada modo (radio normal o control remoto)
    private void configurarModoApp() {
        try { pintarFilaModo(); } catch (Throwable t) {}
        int[] soloRadio = { R.id.filaMusica, R.id.filaCaratulas, R.id.filaReproduccion, R.id.filaWifi };
        int[] soloControl = { R.id.filaRadioCel, R.id.filaReconectar, R.id.filaVersiones, R.id.filaDesenlazar };
        for (int id : soloRadio) try { findViewById(id).setVisibility(modoControl ? View.GONE : View.VISIBLE); } catch (Throwable t) {}
        for (int id : soloControl) try { findViewById(id).setVisibility(modoControl ? View.VISIBLE : View.GONE); } catch (Throwable t) {}
        try { ((android.widget.CheckBox) findViewById(R.id.chkReconectar)).setChecked(prefs.getBoolean("reconectarAuto", true)); } catch (Throwable t) {}
        if (!modoControl) {
            try { findViewById(R.id.filaRadioCel).setVisibility(View.GONE); } catch (Throwable t) {}
            try { findViewById(R.id.filaWifi).setVisibility(View.VISIBLE); } catch (Throwable t) {}
            try { findViewById(R.id.btnControlWifi).setVisibility(View.VISIBLE); } catch (Throwable t) {}
            return;
        }
        try { findViewById(R.id.btnControlWifi).setVisibility(View.GONE); } catch (Throwable t) {}
        try { findViewById(R.id.filaWifi).setVisibility(View.GONE); } catch (Throwable t) {}
        try { findViewById(R.id.filaRadioCel).setVisibility(View.VISIBLE); pintarFilaRadio(); } catch (Throwable t) {}
        try { apagarServidorWifi(); } catch (Throwable t) {}
        // boton arriba en la pantalla principal: estado de la conexion con el radio
        try {
            android.widget.FrameLayout fl = (android.widget.FrameLayout) findViewById(R.id.btnAjustes).getParent();
            btnRadio = new Button(this);
            btnRadio.setTextSize(14); btnRadio.setTypeface(null, android.graphics.Typeface.BOLD);
            btnRadio.setBackgroundColor(0x77000000); btnRadio.setPadding(dpx(14), 0, dpx(14), 0);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, dpx(44), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            lp.topMargin = dpx(12);
            fl.addView(btnRadio, lp);
            btnRadio.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
                if (modoRadio && radioEnLinea) { abrirVinculoRadio(); return; }
                ultimoIntentoRadio = 0; intentarConectarRadio();
            }});
            pintarBtnRadio();
        } catch (Throwable t) {}
        if (cargarCacheRadio()) enlacePerdido(); else pantallaBuscandoRadio();
        handler.postDelayed(new Runnable(){ public void run(){ intentarConectarRadio(); } }, 800);
        handler.postDelayed(reintentoRadio, 5000);
    }
    // control remoto sin radio: sigue buscando cada 10 segundos mientras la app esta abierta
    private final Runnable reintentoRadio = new Runnable() { public void run() {
        try {
            if (modoControl && !(modoRadio && radioEnLinea) && !conectandoRadio && activo == MainActivity.this && prefs.getBoolean("reconectarAuto", true)) {
                intentosReco++;
                final String ip = radioIp();
                if (ip == null || intentosReco % 3 == 0) { ultimoIntentoRadio = 0; intentarConectarRadio(); }
                else new Thread(new Runnable(){ public void run(){
                    try { final String j = httpGet("http://" + ip + ":8080/api/estado", 1500);
                        if (j.indexOf("\"ver\"") >= 0 && j.indexOf("\"celular\":true") < 0) runOnUiThread(new Runnable(){ public void run(){ if (!(modoRadio && radioEnLinea) && !conectandoRadio) entrarModoRadio(ip, false); } });
                    } catch (Throwable t) {}
                }}).start();
            }
        } catch (Throwable t) {}
        handler.postDelayed(this, 5000);
    }};
    private void pantallaBuscandoRadio() {
        if (!modoControl || modoRadio) return;
        try {
            txtTitle.setText("Buscando el radio...");
            txtArtist.setText("Conecta el radio al mismo WiFi (o al hotspot) y enciende Control WiFi");
            imgArt.setImageDrawable(null); imgArtBg.setImageDrawable(null);
            pintarPlay(false); seek.setProgress(0); txtCur.setText("0:00"); txtDur.setText("0:00");
        } catch (Throwable t) {}
    }
    private void pintarFilaModo() {
        try { ((TextView) findViewById(R.id.txtModoApp)).setText(modoControl ? "El celular no suena: maneja el radio del carro por WiFi." : "Pone la música del USB. Los celulares lo manejan por WiFi."); } catch (Throwable t) {}
        try {
            Button r = (Button) findViewById(R.id.btnModoRep), c = (Button) findViewById(R.id.btnModoCtl);
            Button on = modoControl ? c : r, off = modoControl ? r : c;
            on.setBackgroundColor(accent); on.setTextColor(0xFF1A1200);
            off.setBackgroundResource(R.drawable.card_boton_accent); off.setTextColor(0xFFB8B8C6);
        } catch (Throwable t) {}
    }
    private void cambiarModoApp(final boolean nuevo) {
        if (nuevo == modoControl) return;
        new AlertDialog.Builder(this).setTitle(nuevo ? "Usar como control remoto" : "Usar como reproductor")
            .setMessage(nuevo ? "Esta app dejará de poner su propia música y manejará el radio del carro por WiFi. Se queda enlazada y se reconecta sola.\n\nSe va a reiniciar."
                              : "Esta app pondrá su propia música y encenderá su Control WiFi con los QR.\n\nSe va a reiniciar.")
            .setPositiveButton("Cambiar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d2, int w2) {
                    prefs.edit().putString("modoApp", nuevo ? "control" : "radio").commit();
                    try { if (nuevo) apagarServidorWifi(); } catch (Throwable t) {}
                    try { if (mp != null && prepared && mp.isPlaying()) mp.pause(); } catch (Throwable t) {}
                    android.content.Intent i = new android.content.Intent(MainActivity.this, MainActivity.class);
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    finish(); startActivity(i);
                }
            }).setNegativeButton("Cancelar", null).show();
    }
    // ===== ENLACE: el control no se suelta del radio; si se cae el WiFi, espera y vuelve solo =====
    boolean radioEnLinea = false, huboEnlace = false;
    private int intentosReco = 0;
    private void enlacePerdido() {
        sondeoGen++;
        boolean estabaEnLinea = radioEnLinea;
        radioEnLinea = false;
        pintarBtnRadio(); pintarFilaRadio();
        try { pintarPlay(false); txtArtist.setText("Reconectando con el radio..."); if (txtTitle.getText().length() == 0 || txtTitle.getText().toString().startsWith("Buscando")) txtTitle.setText("Radio del carro"); } catch (Throwable t) {}
        if (estabaEnLinea) Toast.makeText(this, "Se perdió el WiFi. Reconectando solo...", Toast.LENGTH_SHORT).show();
        ultimoIntentoRadio = 0;
    }
    // guarda la musica del radio para mostrarla enseguida la proxima vez que se abra la app
    private void guardarCacheRadio(final ArrayList<Carpeta> cs, final ArrayList<String> nombres, final java.util.HashMap<String, Integer> totales) {
        new Thread(new Runnable(){ public void run(){
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                org.json.JSONArray ca = new org.json.JSONArray();
                for (Carpeta c : cs) {
                    org.json.JSONObject co = new org.json.JSONObject(); co.put("n", c.name); co.put("p", c.path);
                    org.json.JSONArray sa = new org.json.JSONArray();
                    for (Song x : c.songs) { org.json.JSONObject so = new org.json.JSONObject(); so.put("t", x.title); so.put("a", x.artist == null ? "" : x.artist); so.put("p", x.path); sa.put(so); }
                    co.put("s", sa); ca.put(co);
                }
                o.put("carpetas", ca);
                org.json.JSONArray la = new org.json.JSONArray();
                for (String n : nombres) { org.json.JSONObject lo = new org.json.JSONObject(); lo.put("n", n); Integer t = totales.get(n); lo.put("total", t == null ? 0 : t); la.put(lo); }
                o.put("listas", la);
                java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "radio_cache.json"));
                fo.write(o.toString().getBytes("UTF-8")); fo.close();
            } catch (Throwable t) {}
        }}).start();
    }
    private boolean cargarCacheRadio() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "radio_cache.json");
            if (!f.exists() || radioIp() == null) return false;
            byte[] b = new byte[(int) f.length()]; java.io.FileInputStream fi = new java.io.FileInputStream(f); int lei = 0, n; while (lei < b.length && (n = fi.read(b, lei, b.length - lei)) > 0) lei += n; fi.close();
            org.json.JSONObject o = new org.json.JSONObject(new String(b, 0, lei, "UTF-8"));
            org.json.JSONArray ca = o.getJSONArray("carpetas");
            ArrayList<Carpeta> cs = new ArrayList<Carpeta>();
            for (int i = 0; i < ca.length(); i++) {
                org.json.JSONObject co = ca.getJSONObject(i); Carpeta c = new Carpeta(); c.name = co.optString("n"); c.path = co.optString("p");
                org.json.JSONArray sa = co.getJSONArray("s");
                for (int k = 0; k < sa.length(); k++) { org.json.JSONObject so = sa.getJSONObject(k); Song x = new Song(); x.title = so.optString("t"); x.artist = so.optString("a"); x.path = so.optString("p"); try { prepararBuscable(x); } catch (Throwable t) {} c.songs.add(x); }
                cs.add(c);
            }
            if (cs.isEmpty()) return false;
            listasRadioNombres.clear(); listasRadioTotal.clear();
            org.json.JSONArray la = o.optJSONArray("listas");
            if (la != null) for (int i = 0; i < la.length(); i++) { org.json.JSONObject lo = la.getJSONObject(i); listasRadioNombres.add(lo.optString("n")); listasRadioTotal.put(lo.optString("n"), lo.optInt("total")); }
            carpetasLocales.clear(); carpetasLocales.addAll(carpetas);
            carpetas.clear(); carpetas.addAll(cs);
            modoRadio = true; radioEnLinea = false; radioBaseUrl = "http://" + radioIp() + ":8080";
            modo = 0; carpetaAbierta = null; cancionesCarpeta = new ArrayList<Song>();
            construirNombresListas();
            try { adapter.notifyDataSetChanged(); actualizarHeaderLista(); } catch (Throwable t) {}
            return true;
        } catch (Throwable t) { return false; }
    }
    private void mostrarVersiones() {
        final String verRadio = prefs.getString("radioVer", "?");
        int vr = 0; try { vr = Integer.parseInt(verRadio.replaceAll("[^0-9]", "")); } catch (Exception e) {}
        int yo = numeroVersion();
        String msg = "Radio del carro: " + verRadio + "\nEste celular: " + VERSION_RADIO + "\n\n"
            + (vr == 0 ? "Todavía no se sabe la versión del radio. Conéctalo primero." : vr == yo ? "Están iguales." : vr > yo ? "El radio tiene una versión más nueva." : "Este celular tiene una versión más nueva.");
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("Versiones").setMessage(msg).setPositiveButton("OK", null);
        if (vr > 0 && vr > yo && radioEnLinea) b.setNeutralButton("Actualizar celular", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){ actualizarDesdeRadio(); } });
        if (vr > 0 && vr < yo && radioEnLinea) b.setNeutralButton("Actualizar radio", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){ enviarActualizacionRadio(); } });
        b.show();
    }
    private void desenlazarRadio() {
        new AlertDialog.Builder(this).setTitle("Desenlazar radio").setMessage("Este celular olvida el radio. Para volver a enlazarlo, ábrelo con el radio en el mismo WiFi y lo busca solo.")
            .setPositiveButton("Desenlazar", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){
                sondeoGen++; radioEnLinea = false;
                prefs.edit().remove("radioIp").remove("radioVer").remove("verAvisada").apply();
                try { new java.io.File(getFilesDir(), "radio_cache.json").delete(); } catch (Throwable t) {}
                salirModoRadio("Radio desenlazado");
                pintarFilaRadio();
            }}).setNegativeButton("Cancelar", null).show();
    }
    // Ajustes > Modo de esta app
    private void elegirModoApp() {
        final String[] ops = { "Radio del carro", "Control remoto del radio" };
        new AlertDialog.Builder(this).setTitle("Modo de esta app")
            .setSingleChoiceItems(ops, modoControl ? 1 : 0, new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    d.dismiss();
                    final boolean nuevo = (w == 1);
                    if (nuevo == modoControl) return;
                    new AlertDialog.Builder(MainActivity.this).setTitle(nuevo ? "Usar como control remoto" : "Usar como radio")
                        .setMessage(nuevo ? "La app dejará de poner su propia música y manejará el radio del carro por WiFi.\n\nSe va a reiniciar."
                                          : "La app pondrá su propia música y encenderá su Control WiFi con los QR.\n\nSe va a reiniciar.")
                        .setPositiveButton("Cambiar", new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d2, int w2) {
                                prefs.edit().putString("modoApp", nuevo ? "control" : "radio").commit();
                                try { if (nuevo) apagarServidorWifi(); } catch (Throwable t) {}
                                try { if (mp != null && prepared && mp.isPlaying()) mp.pause(); } catch (Throwable t) {}
                                android.content.Intent i = new android.content.Intent(MainActivity.this, MainActivity.class);
                                i.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                finish(); startActivity(i);
                            }
                        }).setNegativeButton("Cancelar", null).show();
                }
            }).setNegativeButton("Cerrar", null).show();
    }
    // Android 6+ pide permiso para leer la musica y para el ecualizador (por reflexion: el radio no tiene estos metodos)
    private boolean tienePermiso(String p) {
        try { Object r = Context.class.getMethod("checkSelfPermission", String.class).invoke(this, p); return ((Integer) r) == 0; } catch (Throwable t) { return true; }
    }
    private void pedirPermisosCelular() {
        ArrayList<String> faltan = new ArrayList<String>();
        String musica = Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_AUDIO" : "android.permission.READ_EXTERNAL_STORAGE";
        if (!tienePermiso(musica)) faltan.add(musica);
        if (!tienePermiso("android.permission.RECORD_AUDIO")) faltan.add("android.permission.RECORD_AUDIO");
        if (faltan.isEmpty()) return;
        try { Activity.class.getMethod("requestPermissions", String[].class, int.class).invoke(this, faltan.toArray(new String[0]), PERMISOS_CEL); } catch (Throwable t) {}
    }
    public void onRequestPermissionsResult(int code, String[] permisos, int[] res) {
        if (code == PERMISOS_CEL) handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 300);
    }

    private String radioIp() { return prefs.getString("radioIp", null); }
    private void pintarFilaRadio() {
        try {
            TextView t = (TextView) findViewById(R.id.txtRadioCel);
            String ip = radioIp();
            t.setText(ip == null ? "Sin enlazar. Toca para buscar el radio" : "Enlazado · " + ip + " · " + prefs.getString("radioVer", "?") + (radioEnLinea ? "  ·  \u25CF Conectado" : "  ·  Reconectando..."));
        } catch (Throwable t) {}
    }
    // {listas, canciones dentro de las listas}
    private static int[] contarListas(org.json.JSONObject ls) {
        int l = 0, c = 0;
        if (ls == null) return new int[]{0, 0};
        java.util.Iterator<String> it = ls.keys();
        while (it.hasNext()) { org.json.JSONArray a = ls.optJSONArray(it.next()); l++; if (a != null) c += a.length(); }
        return new int[]{l, c};
    }
    private static int numeroVersion() { try { return Integer.parseInt(VERSION_RADIO.replaceAll("[^0-9]", "")); } catch (Exception e) { return 0; } }
    private static String nombreBase(String path) {
        if (path == null) return "";
        int i = path.lastIndexOf('/');
        return (i >= 0 ? path.substring(i + 1) : path).toLowerCase(Locale.US);
    }

    // ----- lo que el radio (o el celular) comparte: listas por NOMBRE de archivo (las rutas son distintas) -----
    private String exportarSync() {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("ver", VERSION_RADIO); o.put("vcode", numeroVersion()); o.put("celular", modoControl);
            org.json.JSONObject ls = new org.json.JSONObject();
            java.util.Iterator<String> it = listas.keys();
            while (it.hasNext()) {
                String k = it.next(); org.json.JSONArray a = listas.optJSONArray(k); org.json.JSONArray n = new org.json.JSONArray();
                if (a != null) for (int i = 0; i < a.length(); i++) n.put(nombreBase(a.optString(i)));
                ls.put(k, n);
            }
            o.put("listas", ls);
            try { o.put("orden", new org.json.JSONArray(prefs.getString("ordenListas", "[]"))); } catch (Exception e) { o.put("orden", new org.json.JSONArray()); }
            o.put("canciones", totalCanciones());
            return o.toString();
        } catch (Exception e) { return "{\"ok\":false}"; }
    }
    // Junta las listas que llegan con las de aqui (no borra nada; solo agrega lo que falta). Corre en la pantalla (UI).
    // devuelve {agregadas, faltan (no estan en esta memoria), listasNuevas}
    private int[] mezclarListas(org.json.JSONObject entrantes, org.json.JSONArray orden) {
        int agregadas = 0, faltan = 0, nuevas = 0;
        if (entrantes == null) return new int[]{0, 0, 0};
        java.util.HashMap<String, String> mapa = new java.util.HashMap<String, String>();
        for (Carpeta c : carpetas) {
            if (c == null || c.esLista || c == carpetaBusqueda || c.songs == null) continue;
            for (Song so : c.songs) { String b = nombreBase(so.path); if (!mapa.containsKey(b)) mapa.put(b, so.path); }
        }
        java.util.Iterator<String> it = entrantes.keys();
        while (it.hasNext()) {
            String k = it.next();
            org.json.JSONArray inA = entrantes.optJSONArray(k); if (inA == null) continue;
            org.json.JSONArray local = listas.optJSONArray(k);
            if (local == null) { local = new org.json.JSONArray(); nuevas++; }
            java.util.HashSet<String> ya = new java.util.HashSet<String>();
            for (int i = 0; i < local.length(); i++) ya.add(nombreBase(local.optString(i)));
            for (int i = 0; i < inA.length(); i++) {
                String b = inA.optString(i).toLowerCase(Locale.US);
                if (b.length() == 0 || ya.contains(b)) continue;
                String ruta = mapa.get(b);
                if (ruta == null) { faltan++; continue; }
                local.put(ruta); ya.add(b); agregadas++;
            }
            try { listas.put(k, local); } catch (Exception e) {}
        }
        // orden de las listas: se agregan al final las que no estaban
        try {
            org.json.JSONArray ord = new org.json.JSONArray(prefs.getString("ordenListas", "[]"));
            java.util.HashSet<String> en = new java.util.HashSet<String>();
            for (int i = 0; i < ord.length(); i++) en.add(ord.optString(i));
            if (orden != null) for (int i = 0; i < orden.length(); i++) { String n = orden.optString(i); if (n.length() > 0 && !en.contains(n) && listas.has(n)) { ord.put(n); en.add(n); } }
            prefs.edit().putString("ordenListas", ord.toString()).apply();
        } catch (Exception e) {}
        guardarListas();
        try { construirNombresListas(); adapter.notifyDataSetChanged(); actualizarHeaderLista(); } catch (Throwable t) {}
        try { pintarFav(); } catch (Throwable t) {}
        return new int[]{agregadas, faltan, nuevas};
    }
    // el RADIO recibe las listas del celular
    private String recibirSync(String cuerpo) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(cuerpo);
            int[] r = mezclarListas(o.optJSONObject("listas"), o.optJSONArray("orden"));
            final String aviso = r[0] > 0 || r[2] > 0 ? "Celular sincronizado: +" + r[0] + " canciones en listas" : "Celular sincronizado (sin cambios)";
            handler.post(new Runnable(){ public void run(){ Toast.makeText(MainActivity.this, aviso, Toast.LENGTH_LONG).show(); } });
            return "{\"ok\":true,\"agregadas\":" + r[0] + ",\"faltan\":" + r[1] + ",\"nuevas\":" + r[2] + ",\"ver\":\"" + VERSION_RADIO + "\",\"vcode\":" + numeroVersion() + "}";
        } catch (Exception e) { return "{\"ok\":false,\"msg\":\"datos dañados\"}"; }
    }

    // ----- red: pedir al radio -----
    private static String httpGet(String url, int ms) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(ms); c.setReadTimeout(Math.max(ms, 4000)); c.setUseCaches(false);
        try {
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close(); return new String(bo.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }
    private static String httpPostTexto(String url, String cuerpo) throws Exception {
        byte[] d = cuerpo.getBytes("UTF-8");
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(30000); c.setDoOutput(true); c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8"); c.setFixedLengthStreamingMode(d.length);
        try {
            java.io.OutputStream o = c.getOutputStream(); o.write(d); o.flush(); o.close();
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close(); return new String(bo.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }
    private ArrayList<String> misIps() {
        ArrayList<String> r = new ArrayList<String>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> e = java.net.NetworkInterface.getNetworkInterfaces();
            while (e != null && e.hasMoreElements()) {
                java.net.NetworkInterface ni = e.nextElement();
                try { if (!ni.isUp() || ni.isLoopback()) continue; } catch (Exception x) { continue; }
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) r.add(a.getHostAddress());
                }
            }
        } catch (Exception e) {}
        return r;
    }
    private AlertDialog dialogoEspera(String msg) {
        TextView t = new TextView(this); t.setText(msg); t.setTextSize(17); t.setTextColor(0xFFF4F4F8); t.setPadding(dpx(24), dpx(22), dpx(24), dpx(22));
        AlertDialog d = new AlertDialog.Builder(this).setView(t).setCancelable(false).create();
        d.show(); return d;
    }
    private void mensaje(String titulo, String msg) {
        try { new AlertDialog.Builder(this).setTitle(titulo).setMessage(msg).setPositiveButton("OK", null).show(); } catch (Throwable t) {}
    }

    // ----- menu "Radio del carro" (solo celular) -----
    private void abrirVinculoRadio() {
        final String ip = radioIp();
        String tit = ip == null ? "Radio del carro: sin vincular" : "Radio: " + ip + " (" + prefs.getString("radioVer", "?") + ")";
        final String[] ops = ip == null
            ? new String[]{ "Buscar el radio en el WiFi", "Escribir la dirección del radio" }
            : new String[]{ modoRadio ? "Reconectar al radio" : "Conectar al radio", "Sincronizar listas y favoritas", "Enviar esta versión (" + VERSION_RADIO + ") al radio", "Abrir el control del radio en Chrome", "Buscar el radio otra vez", "Escribir la dirección del radio", "Desvincular" };
        new AlertDialog.Builder(this).setTitle(tit).setItems(ops, new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) {
                String o = ops[w];
                if (o.startsWith("Conectar") || o.startsWith("Reconectar")) { radioApagadoPorUsuario = false; entrarModoRadio(radioIp(), true); }
                else if (o.startsWith("Desconectar")) { radioApagadoPorUsuario = true; salirModoRadio("Usando la música del celular"); }
                else if (o.startsWith("Buscar")) buscarRadio();
                else if (o.startsWith("Escribir")) escribirIpRadio();
                else if (o.startsWith("Sincronizar")) sincronizarConRadio();
                else if (o.startsWith("Enviar")) enviarActualizacionRadio();
                else if (o.startsWith("Abrir")) { try { startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("http://" + radioIp() + ":8080/"))); } catch (Throwable t) {} }
                else if (o.startsWith("Desvincular")) { radioApagadoPorUsuario = true; salirModoRadio(null); prefs.edit().remove("radioIp").remove("radioVer").apply(); pintarFilaRadio(); }
            }
        }).setNegativeButton("Cerrar", null).show();
    }
    private void guardarRadio(String ip, String json) {
        String ver = "?";
        try { ver = new org.json.JSONObject(json).optString("ver", "?"); } catch (Exception e) {}
        prefs.edit().putString("radioIp", ip).putString("radioVer", ver).apply();
        pintarFilaRadio();
    }
    private void escribirIpRadio() {
        final EditText et = new EditText(this);
        et.setHint("Ej: 192.168.43.120"); et.setText(radioIp() == null ? "" : radioIp());
        et.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        new AlertDialog.Builder(this).setTitle("Dirección del radio").setMessage("Es la que sale en el radio en Control WiFi (sin :8080).")
            .setView(et).setPositiveButton("Probar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    final String ip = et.getText().toString().trim().replace("http://", "").replaceAll(":.*$", "").replace("/", "");
                    if (ip.length() == 0) return;
                    final AlertDialog esp = dialogoEspera("Probando " + ip + "...");
                    new Thread(new Runnable(){ public void run(){
                        String j = null; try { j = httpGet("http://" + ip + ":8080/api/estado", 2500); } catch (Throwable t) {}
                        final String json = j;
                        runOnUiThread(new Runnable(){ public void run(){
                            try { esp.dismiss(); } catch (Throwable t) {}
                            if (json != null && json.indexOf("\"celular\":true") >= 0) mensaje("Eso es un celular", ip + " es un celular, no el radio. Escribe la dirección que sale en el radio en Control WiFi.");
                            else if (json != null && json.indexOf("\"ver\"") >= 0) { guardarRadio(ip, json); radioApagadoPorUsuario = false; entrarModoRadio(ip, true); }
                            else mensaje("No responde", "No se encontró el radio en " + ip + ".\n\nRevisa que el radio esté en el mismo WiFi (o en el hotspot del celular) y que tenga encendido Control WiFi.");
                        }});
                    }}).start();
                }
            }).setNegativeButton("Cancelar", null).show();
    }
    // Busca el radio en la red WiFi (o hotspot) del celular. Devuelve {ip, json de estado} o null. (hilo de fondo)
    private String[] escanearRadioEnRed() {
        final ArrayList<String> mias = misIps();
        String vieja = radioIp();
        if (vieja != null) { try { String j = httpGet("http://" + vieja + ":8080/api/estado", 1500); if (j.indexOf("\"ver\"") >= 0 && j.indexOf("\"celular\":true") < 0) return new String[]{ vieja, j }; } catch (Throwable t) {} }
        for (int q = 0; q < mias.size(); q++) {
            String ip = mias.get(q); String pre = ip.substring(0, ip.lastIndexOf('.') + 1);
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(48);
            ArrayList<java.util.concurrent.Future<String>> fs = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 1; i < 255; i++) {
                final String cand = pre + i;
                if (mias.contains(cand)) continue;
                fs.add(ex.submit(new java.util.concurrent.Callable<String>() { public String call() {
                    try { String j = httpGet("http://" + cand + ":8080/api/estado", 600); if (j != null && j.indexOf("\"ver\"") >= 0 && j.indexOf("\"celular\":true") < 0) return cand + "\n" + j; } catch (Throwable t) {}
                    return null;
                }}));
            }
            String[] r = null;
            for (java.util.concurrent.Future<String> f : fs) {
                try { String x = f.get(8, java.util.concurrent.TimeUnit.SECONDS); if (x != null && r == null) { int k = x.indexOf('\n'); r = new String[]{ x.substring(0, k), x.substring(k + 1) }; } } catch (Throwable t) {}
            }
            ex.shutdownNow();
            if (r != null) return r;
        }
        return null;
    }
    private void buscarRadio() {
        final AlertDialog esp = dialogoEspera("Buscando el radio en el WiFi...\n(unos segundos)");
        new Thread(new Runnable(){ public void run(){
            final String[] r = escanearRadioEnRed();
            final String redes = misIps().toString();
            runOnUiThread(new Runnable(){ public void run(){
                try { esp.dismiss(); } catch (Throwable t) {}
                if (r != null) { guardarRadio(r[0], r[1]); radioApagadoPorUsuario = false; entrarModoRadio(r[0], true); }
                else mensaje("No se encontró el radio", "Revisa:\n\n1. El radio está conectado al MISMO WiFi o al hotspot de este celular.\n2. En el radio, Control WiFi está ENCENDIDO.\n\nRedes de este celular: " + redes + "\n\nTambién puedes escribir la dirección a mano.");
            }});
        }}).start();
    }
    // Sincroniza: trae las listas del radio, las junta con las del celular y le devuelve el resultado al radio
    private void sincronizarConRadio() {
        final String ip = radioIp(); if (ip == null) { buscarRadio(); return; }
        final AlertDialog esp = dialogoEspera("Sincronizando con el radio...");
        new Thread(new Runnable(){ public void run(){
            String j = null, err = null;
            try { j = httpGet("http://" + ip + ":8080/api/sync", 4000); } catch (Throwable t) { err = "" + t.getMessage(); }
            final String json = j, error = err;
            runOnUiThread(new Runnable(){ public void run(){
                if (json == null) { try { esp.dismiss(); } catch (Throwable t) {} mensaje("No se pudo conectar", "El radio (" + ip + ") no responde.\n\nRevisa que esté en el mismo WiFi y con Control WiFi encendido. Si cambió de dirección, usa \"Buscar el radio otra vez\".\n\n(" + error + ")"); return; }
                org.json.JSONObject r;
                try { r = new org.json.JSONObject(json); } catch (Exception e) { r = null; }
                if (r == null || !r.has("listas")) {
                    try { esp.dismiss(); } catch (Throwable t) {}
                    mensaje("El radio es una versión vieja", "Esa versión del radio todavía no sabe sincronizar.\n\nPrimero toca \"Enviar esta versión al radio\" e instálala allá.");
                    return;
                }
                if (r.optBoolean("celular", false)) {
                    try { esp.dismiss(); } catch (Throwable t) {}
                    prefs.edit().remove("radioIp").apply(); pintarFilaRadio();
                    mensaje("Eso no es el radio", ip + " es un celular, no el radio.\n\nToca \"Buscar el radio\" otra vez (con el radio conectado al hotspot y Control WiFi encendido).");
                    return;
                }
                final String verRadio = r.optString("ver", "?"); final int vcRadio = r.optInt("vcode", 0);
                final int[] resumenRadio = contarListas(r.optJSONObject("listas"));
                final int cancRadio = r.optInt("canciones", 0);
                prefs.edit().putString("radioVer", verRadio).apply(); pintarFilaRadio();
                final int[] aqui = mezclarListas(r.optJSONObject("listas"), r.optJSONArray("orden"));   // del radio al celular
                final String salida = exportarSync();
                new Thread(new Runnable(){ public void run(){
                    String res = null, e2 = null;
                    try { res = httpPostTexto("http://" + ip + ":8080/api/sync_put", salida); } catch (Throwable t) { e2 = "" + t.getMessage(); }
                    final String rr = res, ee = e2;
                    runOnUiThread(new Runnable(){ public void run(){
                        try { esp.dismiss(); } catch (Throwable t) {}
                        int alla = 0, faltanAlla = 0;
                        try { org.json.JSONObject o = new org.json.JSONObject(rr); alla = o.optInt("agregadas"); faltanAlla = o.optInt("faltan"); } catch (Exception e) {}
                        StringBuilder sb = new StringBuilder();
                        int[] mio = contarListas(listas);
                        sb.append("Radio ").append(ip).append(": ").append(resumenRadio[0]).append(" listas, ").append(resumenRadio[1]).append(" canciones en listas, ").append(cancRadio).append(" canciones en total\n");
                        sb.append("Celular: ").append(mio[0]).append(" listas, ").append(mio[1]).append(" canciones en listas, ").append(totalCanciones()).append(" canciones en total\n\n");
                        sb.append("Del radio al celular: +").append(aqui[0]).append(" canciones en listas");
                        if (aqui[2] > 0) sb.append(" (").append(aqui[2]).append(" listas nuevas)");
                        if (aqui[1] > 0) sb.append("\n   ").append(aqui[1]).append(" no están en este celular");
                        if (rr != null) {
                            sb.append("\n\nDel celular al radio: +").append(alla).append(" canciones en listas");
                            if (faltanAlla > 0) sb.append("\n   ").append(faltanAlla).append(" no están en el radio");
                        } else sb.append("\n\nNo se pudo mandar al radio (").append(ee).append(")");
                        sb.append("\n\nVersión del radio: ").append(verRadio).append("\nVersión del celular: ").append(VERSION_RADIO);
                        final boolean celularMasNuevo = numeroVersion() > vcRadio;
                        if (celularMasNuevo) sb.append("\n\nEl celular tiene una versión MÁS NUEVA.");
                        else if (numeroVersion() < vcRadio) sb.append("\n\nEl radio tiene una versión más nueva que el celular.");
                        AlertDialog.Builder b = new AlertDialog.Builder(MainActivity.this).setTitle("Sincronizado").setMessage(sb.toString()).setPositiveButton("OK", null);
                        if (celularMasNuevo) b.setNeutralButton("Actualizar el radio", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){ enviarActualizacionRadio(); } });
                        try { b.show(); } catch (Throwable t) {}
                    }});
                }}).start();
            }});
        }}).start();
    }
    // Manda el APK de ESTE celular al radio; el radio pregunta "¿Instalar?"
    private void enviarActualizacionRadio() {
        final String ip = radioIp(); if (ip == null) { buscarRadio(); return; }
        final java.io.File apk = new java.io.File(getApplicationInfo().sourceDir);
        new AlertDialog.Builder(this).setTitle("Actualizar el radio")
            .setMessage("Se va a enviar la versión " + VERSION_RADIO + " (" + Math.max(1, apk.length() / (1024 * 1024)) + " MB) al radio.\n\nCuando termine, en la pantalla del radio toca \"Instalar\".")
            .setPositiveButton("Enviar", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface dd, int w){
                final TextView t = new TextView(MainActivity.this); t.setTextSize(17); t.setTextColor(0xFFF4F4F8); t.setPadding(dpx(24), dpx(22), dpx(24), dpx(22)); t.setText("Enviando al radio... 0%");
                final AlertDialog esp = new AlertDialog.Builder(MainActivity.this).setView(t).setCancelable(false).create(); esp.show();
                new Thread(new Runnable(){ public void run(){
                    String res = null, err = null;
                    java.net.HttpURLConnection c = null;
                    try {
                        c = (java.net.HttpURLConnection) new java.net.URL("http://" + ip + ":8080/subir?nombre=" + java.net.URLEncoder.encode("ReproductorJFV_" + VERSION_RADIO + ".apk", "UTF-8") + "&reemplazar=1").openConnection();
                        c.setConnectTimeout(5000); c.setReadTimeout(120000); c.setDoOutput(true); c.setRequestMethod("POST");
                        c.setRequestProperty("Content-Type", "application/octet-stream"); c.setFixedLengthStreamingMode((int) apk.length());
                        java.io.OutputStream o = c.getOutputStream(); java.io.FileInputStream fi = new java.io.FileInputStream(apk);
                        byte[] b = new byte[65536]; int n; long env = 0, tot = apk.length(); int ult = -1;
                        while ((n = fi.read(b)) > 0) {
                            o.write(b, 0, n); env += n;
                            final int pct = (int) (env * 100 / Math.max(1, tot));
                            if (pct != ult) { ult = pct; runOnUiThread(new Runnable(){ public void run(){ t.setText("Enviando al radio... " + pct + "%"); } }); }
                        }
                        fi.close(); o.flush(); o.close();
                        java.io.InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); while (in != null && (n = in.read(b)) > 0) bo.write(b, 0, n);
                        res = c.getResponseCode() + " " + new String(bo.toByteArray(), "UTF-8");
                    } catch (Throwable e) { err = "" + e.getMessage(); }
                    finally { try { if (c != null) c.disconnect(); } catch (Throwable e) {} }
                    final String rr = res, ee = err;
                    runOnUiThread(new Runnable(){ public void run(){
                        try { esp.dismiss(); } catch (Throwable x) {}
                        if (rr != null && rr.startsWith("200")) mensaje("Enviado", "La versión " + VERSION_RADIO + " llegó al radio.\n\nAhora en la pantalla del radio toca \"Instalar\".");
                        else mensaje("No se pudo enviar", rr != null ? rr : ("Se cortó la conexión (" + ee + ")"));
                    }});
                }}).start();
            }}).setNegativeButton("Cancelar", null).show();
    }


    // =====================================================================
    // ===== MODO RADIO: el celular maneja el radio (se conecta solo) ======
    // =====================================================================
    volatile boolean modoRadio = false;
    private boolean radioApagadoPorUsuario = false, rescanAlSalir = false, conectandoRadio = false, arrastrandoSeek = false, ofrecidaVersion = false;
    private long ultimoIntentoRadio = 0;
    private volatile int sondeoGen = 0;
    private String radioIdActual = null, radioBaseUrl = null;
    private Button btnRadio;
    private final ArrayList<Carpeta> carpetasLocales = new ArrayList<Carpeta>();
    private final ArrayList<String> listasRadioNombres = new ArrayList<String>();
    private final java.util.HashMap<String, Integer> listasRadioTotal = new java.util.HashMap<String, Integer>();

    private void pintarBtnRadio() {
        if (btnRadio == null) return;
        if (modoRadio && radioEnLinea) { btnRadio.setText("\u25CF Radio conectado"); btnRadio.setTextColor(0xFF4ECB7A); }
        else if (modoRadio) { btnRadio.setText("\u25CF Reconectando..."); btnRadio.setTextColor(0xFFFFB020); }
        else if (conectandoRadio) { btnRadio.setText("Buscando radio..."); btnRadio.setTextColor(0xFFB8B8C6); }
        else { btnRadio.setText("Buscar radio"); btnRadio.setTextColor(0xFFF4F4F8); }
    }
    // Al abrir la app (o volver a ella): si el radio esta en el mismo WiFi, se conecta solo. Sin avisos si no lo encuentra.
    private void intentarConectarRadio() {
        if (!modoControl || (modoRadio && radioEnLinea) || conectandoRadio) return;
        if (System.currentTimeMillis() - ultimoIntentoRadio < 8000) return;
        ultimoIntentoRadio = System.currentTimeMillis();
        conectandoRadio = true; pintarBtnRadio();
        new Thread(new Runnable(){ public void run(){
            final String[] r = escanearRadioEnRed();
            runOnUiThread(new Runnable(){ public void run(){
                conectandoRadio = false;
                if (r != null) { guardarRadio(r[0], r[1]); entrarModoRadio(r[0], false); }
                else pintarBtnRadio();
            }});
        }}).start();
    }
    // Trae del radio las carpetas, canciones y listas, y pasa la app a "Modo Radio"
    private void entrarModoRadio(final String ip, final boolean avisar) {
        if (ip == null) { if (avisar) buscarRadio(); return; }
        conectandoRadio = true; pintarBtnRadio();
        final AlertDialog esp = avisar ? dialogoEspera("Conectando con el radio...") : null;
        new Thread(new Runnable(){ public void run(){
            final ArrayList<Carpeta> remotas = new ArrayList<Carpeta>();
            final ArrayList<String> nombres = new ArrayList<String>();
            final java.util.HashMap<String, Integer> totales = new java.util.HashMap<String, Integer>();
            String est = null, error = null;
            try {
                String base = "http://" + ip + ":8080";
                est = httpGet(base + "/api/estado", 3000);
                if (est.indexOf("\"celular\":true") >= 0) throw new Exception("esa dirección es un celular");
                org.json.JSONArray cs = new org.json.JSONArray(httpGet(base + "/api/carpetas", 8000));
                for (int i = 0; i < cs.length(); i++) {
                    org.json.JSONObject co = cs.getJSONObject(i);
                    Carpeta c = new Carpeta(); c.name = co.optString("n"); c.path = "radio:" + co.optInt("c");
                    org.json.JSONArray ss = new org.json.JSONArray(httpGet(base + "/api/canciones?c=" + co.optInt("c"), 8000));
                    for (int k = 0; k < ss.length(); k++) {
                        org.json.JSONObject so = ss.getJSONObject(k);
                        Song x = new Song(); x.title = so.optString("t"); x.artist = so.optString("a"); x.path = "radio:" + so.optInt("c") + ":" + so.optInt("s");
                        try { prepararBuscable(x); } catch (Throwable t) {}
                        c.songs.add(x);
                    }
                    remotas.add(c);
                }
                try {
                    org.json.JSONArray ls = new org.json.JSONArray(httpGet(base + "/api/listas", 5000));
                    for (int i = 0; i < ls.length(); i++) { org.json.JSONObject lo = ls.getJSONObject(i); nombres.add(lo.optString("n")); totales.put(lo.optString("n"), lo.optInt("total")); }
                } catch (Throwable t) {}
            } catch (Throwable t) { error = t.getMessage(); }
            final String estado = est, err = error;
            runOnUiThread(new Runnable(){ public void run(){
                conectandoRadio = false;
                try { if (esp != null) esp.dismiss(); } catch (Throwable t) {}
                if (err != null) { pintarBtnRadio(); pintarFilaRadio(); if (avisar) mensaje("No se pudo conectar", "El radio (" + ip + ") no responde.\n\nRevisa que esté en el mismo WiFi y con Control WiFi encendido.\n\n(" + err + ")"); return; }
                // la musica del celular se pausa: ahora suena el radio
                try { if (mp != null && prepared && mp.isPlaying()) { mp.pause(); pintarPlay(false); } } catch (Throwable t) {}
                boolean yaEstaba = modoRadio;
                if (!modoRadio) { carpetasLocales.clear(); carpetasLocales.addAll(carpetas); }
                modoRadio = true; radioEnLinea = true; intentosReco = 0; radioBaseUrl = "http://" + ip + ":8080"; radioIdActual = null;
                carpetas.clear(); carpetas.addAll(remotas);
                listasRadioNombres.clear(); listasRadioNombres.addAll(nombres);
                listasRadioTotal.clear(); listasRadioTotal.putAll(totales);
                if (!yaEstaba || modo == 0) { modo = 0; carpetaAbierta = null; cancionesCarpeta = new ArrayList<Song>(); }
                guardarCacheRadio(remotas, nombres, totales);
                pintarFilaRadio();
                construirNombresListas();
                try { adapter.notifyDataSetChanged(); actualizarHeaderLista(); } catch (Throwable t) {}
                pintarBtnRadio();
                if (estado != null) aplicarEstadoRadio(estado);
                iniciarSondeoRadio();
                Toast.makeText(MainActivity.this, huboEnlace ? "Enlace con el radio recuperado" : "Conectado al radio", Toast.LENGTH_SHORT).show(); huboEnlace = true;
                revisarVersionesRadio(estado);
            }});
        }}).start();
    }
    private void salirModoRadio(String aviso) {
        sondeoGen++;
        if (!modoRadio) { pintarBtnRadio(); return; }
        modoRadio = false; radioIdActual = null; rutaActualCache = null;
        carpetas.clear(); carpetas.addAll(carpetasLocales);
        modo = 0; carpetaAbierta = null; cancionesCarpeta = new ArrayList<Song>();
        construirNombresListas();
        try { adapter.notifyDataSetChanged(); actualizarHeaderLista(); } catch (Throwable t) {}
        try { imgArt.setImageDrawable(null); imgArtBg.setImageDrawable(null); } catch (Throwable t) {}
        Song s = cancionActual();
        txtTitle.setText(s != null ? s.title : "Sonido JFV"); txtArtist.setText(s != null && s.artist != null ? s.artist : "");
        try { pintarPlay(mp != null && prepared && mp.isPlaying()); } catch (Throwable t) {}
        pintarBtnRadio();
        if (rescanAlSalir || carpetas.isEmpty()) { rescanAlSalir = false; escanearMusica(); }
        if (aviso != null) Toast.makeText(this, aviso, Toast.LENGTH_LONG).show();
        pantallaBuscandoRadio();
    }
    // Le pregunta al radio cada segundo que esta sonando (mientras la app esta abierta)
    private void iniciarSondeoRadio() {
        final int gen = ++sondeoGen;
        final String base = radioBaseUrl;
        if (base == null) return;
        new Thread(new Runnable(){ public void run(){
            int fallos = 0;
            while (modoRadio && gen == sondeoGen) {
                try {
                    final String j = httpGet(base + "/api/estado", 2500); fallos = 0;
                    runOnUiThread(new Runnable(){ public void run(){ if (modoRadio && gen == sondeoGen) aplicarEstadoRadio(j); } });
                } catch (Throwable t) {
                    fallos++;
                    if (fallos >= 3) { runOnUiThread(new Runnable(){ public void run(){ if (gen == sondeoGen) { if (modoControl) enlacePerdido(); else salirModoRadio("Se perdió la conexión con el radio"); } } }); break; }
                }
                try { Thread.sleep(1000); } catch (Throwable t) {}
            }
        }}).start();
    }
    // Pinta en el celular lo que suena en el radio
    private void aplicarEstadoRadio(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            if (!o.has("sonando")) return;
            String t = o.optString("titulo", ""), a = o.optString("artista", "");
            txtTitle.setText(t.length() > 0 ? t : "Radio conectado");
            txtArtist.setText(a.length() > 0 ? a : "Sonando en el radio");
            int dur = o.optInt("dur", 0), pos = o.optInt("pos", 0);
            if (!arrastrandoSeek) { seek.setMax(Math.max(1, dur)); seek.setProgress(Math.min(pos, Math.max(1, dur))); txtCur.setText(fmt(pos)); }
            txtDur.setText(fmt(dur));
            pintarPlay(o.optBoolean("sonando", false));
            int ma = o.optInt("aleatorio", 0); if (ma != modoAleat) { modoAleat = ma; shuffle = ma > 0; pintarShuffle(); }
            int rp = o.optBoolean("repetir", false) ? 1 : 0; if (rp != repeat) { repeat = rp; pintarRepeat(); }
            String ruta = "radio:" + o.optInt("c", -1) + ":" + o.optInt("s", -1);
            if (!ruta.equals(rutaActualCache)) { rutaActualCache = ruta; try { adapter.notifyDataSetChanged(); } catch (Throwable x) {} }
            String id = o.optString("id", "");
            if (!id.equals(radioIdActual)) { radioIdActual = id; cargarCaratulaRadio(); }
        } catch (Throwable t) {}
    }
    private void cargarCaratulaRadio() {
        final String base = radioBaseUrl; if (base == null) return;
        new Thread(new Runnable(){ public void run(){
            Bitmap b = null;
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(base + "/caratula?x=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(3000); c.setReadTimeout(6000);
                if (c.getResponseCode() == 200) { java.io.InputStream in = c.getInputStream(); b = BitmapFactory.decodeStream(in); in.close(); }
                c.disconnect();
            } catch (Throwable t) {}
            final Bitmap bm = b;
            runOnUiThread(new Runnable(){ public void run(){
                if (!modoRadio) return;
                try {
                    if (bm != null) { imgArt.setImageBitmap(bm); imgArtBg.setImageBitmap(bm); }
                    else { imgArt.setImageDrawable(null); imgArtBg.setImageDrawable(null); }
                } catch (Throwable t) {}
            }});
        }}).start();
    }
    // Manda una orden al radio y pinta la respuesta enseguida
    private void radioCmd(final String ruta) {
        final String base = radioBaseUrl;
        if (base == null || !radioEnLinea) { Toast.makeText(this, "Reconectando con el radio...", Toast.LENGTH_SHORT).show(); ultimoIntentoRadio = 0; intentarConectarRadio(); return; }
        new Thread(new Runnable(){ public void run(){
            try {
                final String j = httpGet(base + ruta, 4000);
                if (j != null && j.indexOf("\"sonando\"") >= 0) runOnUiThread(new Runnable(){ public void run(){ if (modoRadio) aplicarEstadoRadio(j); } });
            } catch (Throwable t) {
                runOnUiThread(new Runnable(){ public void run(){ Toast.makeText(MainActivity.this, "El radio no respondió", Toast.LENGTH_SHORT).show(); } });
            }
        }}).start();
    }
    // radio:c:s  -> cancion de una carpeta del radio ;  rl:i:nombre -> cancion de una lista del radio
    private void tocarEnRadio(Song s) {
        if (s == null || s.path == null) return;
        if (s.path.startsWith("radio:")) { String[] p = s.path.split(":"); if (p.length >= 3) radioCmd("/api/tocar?c=" + p[1] + "&s=" + p[2]); }
        else if (s.path.startsWith("rl:")) { int k = s.path.indexOf(':', 3); radioCmd("/api/lista_tocar?n=" + enc(s.path.substring(k + 1)) + "&i=" + s.path.substring(3, k)); }
    }
    private void abrirListaRadio(final String nombre) {
        final String base = radioBaseUrl; if (base == null) return;
        new Thread(new Runnable(){ public void run(){
            final ArrayList<Song> arr = new ArrayList<Song>();
            try {
                org.json.JSONArray a = new org.json.JSONArray(httpGet(base + "/api/lista_ver?n=" + enc(nombre), 6000));
                for (int i = 0; i < a.length(); i++) { org.json.JSONObject o = a.getJSONObject(i); Song x = new Song(); x.title = o.optString("t"); x.artist = o.optString("a"); x.path = "rl:" + o.optInt("i") + ":" + nombre; arr.add(x); }
            } catch (Throwable t) {}
            runOnUiThread(new Runnable(){ public void run(){
                if (!modoRadio) return;
                carpetaAbierta = new Carpeta(); carpetaAbierta.name = nombre; carpetaAbierta.esLista = true; carpetaAbierta.songs = arr;
                cancionesCarpeta = arr; modo = 1;
                adapter.notifyDataSetChanged(); list.setSelection(0); actualizarHeaderLista();
            }});
        }}).start();
    }
    // "+ Lista" conectado al radio: agrega la que suena a una lista DEL RADIO
    private void masListaRadio() {
        final ArrayList<String> ops = new ArrayList<String>(listasRadioNombres); ops.add("+ Crear nueva lista");
        new AlertDialog.Builder(this).setTitle("Agregar a una lista del radio").setItems(ops.toArray(new String[0]), new android.content.DialogInterface.OnClickListener(){
            public void onClick(android.content.DialogInterface d, int w) {
                if (w < listasRadioNombres.size()) { radioCmd("/api/lista_agregar?n=" + enc(ops.get(w)) + "&actual=1"); Toast.makeText(MainActivity.this, "Agregada a " + ops.get(w), Toast.LENGTH_SHORT).show(); return; }
                final EditText et = new EditText(MainActivity.this); et.setHint("Nombre de la lista");
                new AlertDialog.Builder(MainActivity.this).setTitle("Nueva lista en el radio").setView(et).setPositiveButton("Crear", new android.content.DialogInterface.OnClickListener(){
                    public void onClick(android.content.DialogInterface d2, int w2) {
                        final String n = et.getText().toString().trim(); if (n.length() == 0) return;
                        final String base = radioBaseUrl;
                        new Thread(new Runnable(){ public void run(){
                            try { httpGet(base + "/api/lista_crear?n=" + enc(n), 4000); httpGet(base + "/api/lista_agregar?n=" + enc(n) + "&actual=1", 4000); } catch (Throwable t) {}
                            runOnUiThread(new Runnable(){ public void run(){ if (!listasRadioNombres.contains(n)) listasRadioNombres.add(n); listasRadioTotal.put(n, 1); construirNombresListas(); adapter.notifyDataSetChanged(); Toast.makeText(MainActivity.this, "Lista creada en el radio", Toast.LENGTH_SHORT).show(); } });
                        }}).start();
                    }}).setNegativeButton("Cancelar", null).show();
            }}).show();
    }
    // Si el radio y el celular tienen versiones distintas, ofrece igualarlas (una vez por sesion)
    private void revisarVersionesRadio(String estadoJson) {
        if (ofrecidaVersion || estadoJson == null) return;
        String ver = "?"; try { ver = new org.json.JSONObject(estadoJson).optString("ver", "?"); } catch (Exception e) {}
        int vr = 0; try { vr = Integer.parseInt(ver.replaceAll("[^0-9]", "")); } catch (Exception e) {}
        int yo = numeroVersion();
        if (vr == 0 || vr == yo) return;
        ofrecidaVersion = true;
        String clave = ver + "|" + VERSION_RADIO;
        if (clave.equals(prefs.getString("verAvisada", ""))) return;   // ya se aviso de estas versiones
        prefs.edit().putString("verAvisada", clave).apply();
        final String verRadio = ver;
        if (vr > yo) {
            new AlertDialog.Builder(this).setTitle("Actualización disponible")
                .setMessage("El radio tiene la versión " + verRadio + " y este celular la " + VERSION_RADIO + ".\n\n¿Actualizar este celular desde el radio?")
                .setPositiveButton("Actualizar", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){ actualizarDesdeRadio(); } })
                .setNegativeButton("Ahora no", null).show();
        } else {
            new AlertDialog.Builder(this).setTitle("El radio está atrasado")
                .setMessage("Este celular tiene la versión " + VERSION_RADIO + " y el radio la " + verRadio + ".\n\n¿Enviarle esta versión al radio?")
                .setPositiveButton("Enviar al radio", new android.content.DialogInterface.OnClickListener(){ public void onClick(android.content.DialogInterface d, int w){ enviarActualizacionRadio(); } })
                .setNegativeButton("Ahora no", null).show();
        }
    }
    // Descarga la app del radio y abre el instalador del celular
    private void actualizarDesdeRadio() {
        final String base = radioBaseUrl; if (base == null) return;
        final TextView t = new TextView(this); t.setTextSize(17); t.setTextColor(0xFFF4F4F8); t.setPadding(dpx(24), dpx(22), dpx(24), dpx(22)); t.setText("Descargando del radio... 0%");
        final AlertDialog esp = new AlertDialog.Builder(this).setView(t).setCancelable(false).create(); esp.show();
        new Thread(new Runnable(){ public void run(){
            java.io.File dest = new java.io.File(getCacheDir(), "desde_radio.apk");
            String err = null;
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(base + "/app.apk").openConnection();
                c.setConnectTimeout(5000); c.setReadTimeout(60000);
                long tot = c.getContentLength(); java.io.InputStream in = c.getInputStream(); java.io.FileOutputStream fo = new java.io.FileOutputStream(dest);
                byte[] b = new byte[65536]; int n; long lei = 0; int ult = -1;
                while ((n = in.read(b)) > 0) { fo.write(b, 0, n); lei += n; final int pct = tot > 0 ? (int) (lei * 100 / tot) : 0; if (pct != ult) { ult = pct; runOnUiThread(new Runnable(){ public void run(){ t.setText("Descargando del radio... " + pct + "%"); } }); } }
                fo.close(); in.close(); c.disconnect();
                if (tot > 0 && lei < tot) err = "llegó incompleta";
            } catch (Throwable e) { err = e.getMessage(); }
            final String er = err; final java.io.File f = dest;
            runOnUiThread(new Runnable(){ public void run(){
                try { esp.dismiss(); } catch (Throwable x) {}
                if (er != null) mensaje("No se pudo descargar", er); else instalarApk(f);
            }});
        }}).start();
    }

    // ===== Actualizacion por control remoto: llega un APK, se compara la version y se pregunta =====
    private void revisarActualizacion(final java.io.File apk) {
        if (apk == null || !apk.exists()) return;
        android.content.pm.PackageManager pm = getPackageManager();
        android.content.pm.PackageInfo nuevo = null, actual = null;
        try { nuevo = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0); } catch (Throwable t) {}
        if (nuevo == null) { Toast.makeText(this, "El APK recibido está dañado o incompleto", Toast.LENGTH_LONG).show(); return; }
        if (!getPackageName().equals(nuevo.packageName)) return;   // es otra app: solo se guarda en Archivos
        try { actual = pm.getPackageInfo(getPackageName(), 0); } catch (Throwable t) {}
        int vNuevo = nuevo.versionCode, vActual = (actual != null) ? actual.versionCode : 0;
        String nomNuevo = (nuevo.versionName != null) ? nuevo.versionName : ("v" + vNuevo);
        if (vNuevo == vActual) { Toast.makeText(this, "Ese APK es la misma versión que ya tienes (" + VERSION_RADIO + ")", Toast.LENGTH_LONG).show(); return; }
        String msg = (vNuevo > vActual)
            ? "Llegó una actualización del radio.\n\nVersión instalada: " + VERSION_RADIO + "\nVersión nueva: " + nomNuevo + "\n\n¿Quieres instalarla ahora?"
            : "Llegó una versión MÁS VIEJA del radio.\n\nVersión instalada: " + VERSION_RADIO + "\nVersión recibida: " + nomNuevo + "\n\nAndroid no deja bajar de versión sin desinstalar. ¿Intentar instalarla igual?";
        try {
            new AlertDialog.Builder(this)
                .setTitle(vNuevo > vActual ? "Nueva actualización" : "Versión anterior")
                .setMessage(msg)
                .setPositiveButton("Instalar", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { instalarApk(apk); } })
                .setNegativeButton("Ahora no", null)
                .show();
        } catch (Throwable t) {}
    }
    private void instalarApk(java.io.File apk) {
        try {
            apk.setReadable(true, false);   // el instalador de Android tiene que poder leerlo
            try { android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder().build()); } catch (Throwable t) {}
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
            if (Build.VERSION.SDK_INT >= 24) {
                // celulares modernos: el archivo se entrega por ApkProvider desde la cache
                java.io.File enCache = apk;
                if (!apk.getParentFile().getAbsolutePath().equals(getCacheDir().getAbsolutePath())) {
                    enCache = new java.io.File(getCacheDir(), "actualizacion.apk");
                    java.io.FileInputStream fi = new java.io.FileInputStream(apk); java.io.FileOutputStream fo = new java.io.FileOutputStream(enCache);
                    byte[] b = new byte[65536]; int n; while ((n = fi.read(b)) > 0) fo.write(b, 0, n); fi.close(); fo.close();
                }
                i.setDataAndType(Uri.parse("content://" + ApkProvider.AUTORIDAD + "/" + enCache.getName()), "application/vnd.android.package-archive");
                i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                i.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            }
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "No se pudo abrir el instalador: " + t.getMessage() + "\nActiva 'Orígenes desconocidos' en Ajustes de Android › Seguridad", Toast.LENGTH_LONG).show();
        }
    }
    private ServidorWifi.Callback crearCallbackWifi() {
        return new ServidorWifi.Callback() {
                public java.io.File carpetaDestino(String nombre) {
                    String n = (nombre == null) ? "" : nombre.toLowerCase(java.util.Locale.US);
                    if (n.endsWith(".mp4") || n.endsWith(".3gp") || n.endsWith(".m4v") || n.endsWith(".mkv")
                        || n.endsWith(".webm") || n.endsWith(".avi") || n.endsWith(".mov")) {
                        return carpetaVideos();   // los videos van a la carpeta Videos
                    }
                    if (n.endsWith(".apk") || n.endsWith(".zip") || n.endsWith(".pdf") || n.endsWith(".txt")
                        || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".rar")
                        || n.endsWith(".doc") || n.endsWith(".docx") || n.endsWith(".xls") || n.endsWith(".xlsx")) {
                        return carpetaArchivos();  // APK y otros archivos van a la carpeta Archivos
                    }
                    return carpetaDescarga();     // la música va a Descarga
                }
                // carpeta que el usuario escogio o creo desde el celular (solo para musica)
                public java.io.File carpetaElegida(String nombreCarpeta) {
                    try {
                        String limpio = nombreCarpeta.replaceAll("[\\/:*?\"<>|]", "").trim();
                        if (limpio.length() == 0 || limpio.equals(".") || limpio.equals("..")) return null;
                        // 1) si ya existe una carpeta de musica con ese nombre, va ahi
                        for (int k = 0; k < carpetas.size(); k++) {
                            Carpeta cc = carpetas.get(k);
                            if (cc == null || cc.esLista || cc.path == null || cc.name == null) continue;
                            if (cc.name.equalsIgnoreCase(limpio)) { java.io.File f = new java.io.File(cc.path); if (f.isDirectory() && f.canWrite()) return f; }
                        }
                        // 2) si no, se crea nueva en la raiz de la memoria USB (al lado de Descarga)
                        java.io.File base = null;
                        try { java.io.File d = carpetaDescarga(); if (d != null) base = d.getParentFile(); } catch (Throwable e) {}
                        if (base == null) return null;
                        java.io.File f = new java.io.File(base, limpio);
                        if (!f.exists()) f.mkdirs();
                        return (f.isDirectory() && f.canWrite()) ? f : null;
                    } catch (Throwable e) { return null; }
                }
                public void archivoRecibido(String nombre) {
                    final String nom = (nombre == null) ? "" : nombre;
                    String ln = nom.toLowerCase(java.util.Locale.US);
                    final boolean noMusica = ln.endsWith(".apk")||ln.endsWith(".zip")||ln.endsWith(".pdf")||ln.endsWith(".txt")
                        ||ln.endsWith(".rar")||ln.endsWith(".jpg")||ln.endsWith(".jpeg")||ln.endsWith(".png")
                        ||ln.endsWith(".doc")||ln.endsWith(".docx")||ln.endsWith(".xls")||ln.endsWith(".xlsx");
                    runOnUiThread(new Runnable() { public void run() {
                        Toast.makeText(MainActivity.this, "Recibido: " + nom, Toast.LENGTH_SHORT).show();
                        if (!noMusica) escanearMusica();   // solo re-escanear si es musica/video
                        // si llego un APK del radio, ver si es una version nueva y preguntar si se instala
                        if (nom.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                            try { revisarActualizacion(new java.io.File(carpetaArchivos(), nom)); } catch (Throwable t) {}
                        }
                    }});
                }
            };
    }
    // Boton de Ajustes: enciende (si hace falta) y muestra el QR con la direccion
    // icono de WiFi dibujado (Android 4.2 no tiene emoji): 3 arcos y un punto
    private android.graphics.drawable.BitmapDrawable iconoWifi(int color) {
        float d = getResources().getDisplayMetrics().density;
        int S = (int) (22 * d);
        Bitmap b = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(color); p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2.2f * d); p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        float cx = S / 2f, cy = S * 0.86f;
        for (int i = 1; i <= 3; i++) {
            float r = S * 0.24f * i;
            c.drawArc(new android.graphics.RectF(cx - r, cy - r, cx + r, cy + r), 225, 90, false, p);
        }
        p.setStyle(android.graphics.Paint.Style.FILL); c.drawCircle(cx, cy - 0.5f * d, 2.2f * d, p);
        android.graphics.drawable.BitmapDrawable bd = new android.graphics.drawable.BitmapDrawable(getResources(), b);
        bd.setBounds(0, 0, S, S);
        return bd;
    }
    // boton "Control WiFi" en Canciones: verde si el control ya esta encendido
    private void pintarBotonControl() {
        try {
            Button b = (Button) findViewById(R.id.btnControlWifi);
            boolean on = servidor != null && servidor.activo();
            int col = on ? 0xFF4ECB7A : accent;
            b.setCompoundDrawables(iconoWifi(col), null, null, null);
            b.setTextColor(on ? 0xFF4ECB7A : 0xFFF4F4F8);
        } catch (Throwable t) {}
    }
    private void alternarServidorWifi() {
        if (!iniciarServidorWifi()) {
            Toast.makeText(this, "No se pudo encender el control", Toast.LENGTH_LONG).show();
            return;
        }
        String ip = ipWifi();
        if (ip == null) {
            new AlertDialog.Builder(this).setTitle("Control encendido")
                .setMessage("El radio todavía no está conectado a una red WiFi. Prende el hotspot del celular, conecta el radio a esa red y vuelve a tocar este botón para ver la dirección.")
                .setPositiveButton("OK", null)
                .setNegativeButton("Apagar control", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { apagarServidorWifi(); }
                }).show();
            return;
        }
        final String url = "http://" + ip + ":" + servidor.puerto;
        float dens = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout ly = new android.widget.LinearLayout(this);
        ly.setOrientation(android.widget.LinearLayout.VERTICAL);
        ly.setGravity(android.view.Gravity.CENTER);
        int pad = (int) (10 * dens); ly.setPadding(pad, pad, pad, pad);
        TextView tv1 = new TextView(this);
        tv1.setText("En el celular escanea el QR o escribe la dirección. Ahí controlas el radio y envías archivos:");
        tv1.setTextColor(0xFFF4F4F8); tv1.setGravity(android.view.Gravity.CENTER); tv1.setTextSize(13);
        ImageView iv = new ImageView(this);
        Bitmap qr = generarQR(url, 400);
        if (qr != null) iv.setImageBitmap(qr);
        int qs = (int) (150 * dens);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(qs, qs);
        lp.topMargin = (int) (8 * dens); lp.bottomMargin = (int) (8 * dens); iv.setLayoutParams(lp);
        TextView tv2 = new TextView(this);
        tv2.setText(url);
        tv2.setTextColor(0xFFFFB300); tv2.setGravity(android.view.Gravity.CENTER);
        tv2.setTextSize(24); tv2.setTypeface(null, android.graphics.Typeface.BOLD);
        TextView tv3 = new TextView(this);
        tv3.setText("(si tu celular no lee QR, escribe esa dirección en el navegador)");
        tv3.setTextColor(0xFF8B8B9A); tv3.setGravity(android.view.Gravity.CENTER); tv3.setTextSize(11);
        tv3.setPadding(0, (int)(4*dens), 0, 0);
        ly.addView(tv1); ly.addView(iv); ly.addView(tv2); ly.addView(tv3);
        // segundo QR: instalar la app en el celular (Android). En iPhone abre el control normal.
        try {
            android.widget.LinearLayout col2 = new android.widget.LinearLayout(this);
            col2.setOrientation(android.widget.LinearLayout.VERTICAL); col2.setGravity(android.view.Gravity.CENTER);
            TextView ta = new TextView(this); ta.setText("Instalar la app en el celular (una sola vez). Después se conecta sola:");
            ta.setTextColor(0xFFF4F4F8); ta.setGravity(android.view.Gravity.CENTER); ta.setTextSize(13);
            ImageView iv2 = new ImageView(this); Bitmap qr2 = generarQR(url + "/instalar", 400); if (qr2 != null) iv2.setImageBitmap(qr2);
            android.widget.LinearLayout.LayoutParams lp2 = new android.widget.LinearLayout.LayoutParams(qs, qs);
            lp2.topMargin = (int) (8 * dens); lp2.bottomMargin = (int) (8 * dens); iv2.setLayoutParams(lp2);
            TextView tb = new TextView(this); tb.setText("Android: instala la app\niPhone: abre el control");
            tb.setTextColor(0xFF8B8B9A); tb.setGravity(android.view.Gravity.CENTER); tb.setTextSize(11);
            col2.addView(ta); col2.addView(iv2); col2.addView(tb);
            // en el radio (pantalla ancha) los dos QR van lado a lado
            android.widget.LinearLayout fila = new android.widget.LinearLayout(this);
            fila.setOrientation(android.widget.LinearLayout.HORIZONTAL); fila.setGravity(android.view.Gravity.CENTER);
            android.widget.LinearLayout col1 = new android.widget.LinearLayout(this);
            col1.setOrientation(android.widget.LinearLayout.VERTICAL); col1.setGravity(android.view.Gravity.CENTER);
            ly.removeAllViews(); col1.addView(tv1); col1.addView(iv); col1.addView(tv2); col1.addView(tv3);
            android.widget.LinearLayout.LayoutParams lc = new android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lc.leftMargin = pad; lc.rightMargin = pad;
            fila.addView(col1, lc); fila.addView(col2, new android.widget.LinearLayout.LayoutParams(lc));
            ly.addView(fila);
        } catch (Throwable t) {}
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(ly);
        new AlertDialog.Builder(this)
            .setTitle("Control por WiFi — ENCENDIDO")
            .setView(sv)
            .setPositiveButton("Entendido", null)
            .setNegativeButton("Apagar control", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) { apagarServidorWifi(); Toast.makeText(MainActivity.this, "Control apagado", Toast.LENGTH_SHORT).show(); }
            }).show();
    }
    // ===== CONTROL REMOTO DESDE EL CELULAR =====
    private String paginaControlCache = null;
    // Ejecuta en el hilo de la pantalla y espera el resultado (max 3 s)
    private String enUi(final java.util.concurrent.Callable<String> c) {
        final String[] res = new String[]{ "{}" };
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        runOnUiThread(new Runnable() { public void run() {
            try { res[0] = c.call(); } catch (Throwable e) { res[0] = "{\"error\":\"" + e + "\"}"; }
            latch.countDown();
        }});
        try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) {}
        return res[0];
    }
    private java.util.HashMap<String,String> parametros(String ruta) {
        java.util.HashMap<String,String> m = new java.util.HashMap<String,String>();
        int q = ruta.indexOf('?'); if (q < 0) return m;
        for (String par : ruta.substring(q + 1).split("&")) {
            int e = par.indexOf('=');
            try {
                if (e > 0) m.put(par.substring(0, e), java.net.URLDecoder.decode(par.substring(e + 1), "UTF-8"));
                else m.put(par, "");
            } catch (Exception ex) {}
        }
        return m;
    }
    private int entero(String s, int def) { try { return Integer.parseInt(s); } catch (Exception e) { return def; } }
    private String ultPathIdx = null; private int ultC = -1, ultS = -1;
    private String estadoJson() throws Exception {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("ver", VERSION_RADIO);
        o.put("celular", modoControl);   // un control remoto no se encuentra a si mismo (ni a otro control)
        Song s = cancionActual();
        o.put("titulo", s != null ? (s.title != null && s.title.length() > 0 ? s.title : nombreDe(s)) : "");
        o.put("artista", s != null && s.artist != null && !s.artist.equals("Desconocido") ? s.artist : "");
        o.put("id", s != null && s.path != null ? Integer.toHexString(s.path.hashCode()) : "");
        if (s != null && s.path != null) {   // donde esta la que suena (para editarla desde el celular)
            if (!s.path.equals(ultPathIdx)) { ultPathIdx = s.path; ultC = -1; ultS = -1;
                for (int k = 0; k < carpetas.size() && ultC < 0; k++) { Carpeta cc = carpetas.get(k); if (cc.esLista || cc == carpetaBusqueda || cc.songs == null) continue;
                    for (int i = 0; i < cc.songs.size(); i++) { Song x = cc.songs.get(i); if (x.path != null && x.path.equals(s.path)) { ultC = k; ultS = i; break; } } } }
            o.put("c", ultC); o.put("s", ultS);
        }
        boolean sonando = false; int pos = 0, dur = 0;
        try { if (mp != null && prepared) { sonando = mp.isPlaying(); pos = mp.getCurrentPosition(); dur = mp.getDuration(); } } catch (Exception e) {}
        o.put("sonando", sonando); o.put("pos", pos); o.put("dur", dur);
        o.put("aleatorio", modoAleat);          // 0 en orden, 1 carpeta, 2 todo el USB
        o.put("repetir", repeat == 1);
        o.put("volApp", Math.round(volumenApp() * 100));
        return o.toString();
    }
    private org.json.JSONObject itemCancion(int c, int i, Song s) throws Exception {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("c", c); o.put("s", i);
        o.put("id", s.path != null ? Integer.toHexString(s.path.hashCode()) : "");   // para marcar en el celular la que suena
        o.put("t", s.title != null && s.title.length() > 0 ? s.title : nombreDe(s));
        o.put("a", s.artist != null && !s.artist.equals("Desconocido") ? s.artist : "");
        return o;
    }
    // Busqueda pedida desde el celular: copia rapida en la pantalla, comparacion en el hilo del servidor
    private String buscarRemoto(String qraw) {
        final String q = limpiarTexto(qraw != null ? qraw : "");
        org.json.JSONArray arr = new org.json.JSONArray();
        if (q.length() == 0) return arr.toString();
        final ArrayList<Song> lista = new ArrayList<Song>();
        final ArrayList<int[]> pos = new ArrayList<int[]>();
        enUi(new java.util.concurrent.Callable<String>() { public String call() {
            for (int ci = 0; ci < carpetas.size(); ci++) {
                Carpeta c = carpetas.get(ci);
                if (c.esLista || c == carpetaBusqueda || c.songs == null) continue;
                for (int i = 0; i < c.songs.size(); i++) { lista.add(c.songs.get(i)); pos.add(new int[]{ ci, i }); }
            }
            return "";
        }});
        try {
            String[] palabras = q.split(" ");
            String qJunto = q.replace(" ", "");
            for (int k = 0; k < lista.size() && arr.length() < 100; k++) {
                Song s = lista.get(k);
                prepararBuscable(s);
                boolean ok = true;
                for (String w : palabras) { if (w.length() > 0 && s.buscable.indexOf(w) < 0) { ok = false; break; } }
                if (!ok && qJunto.length() >= 2 && s.buscableJunto.indexOf(qJunto) >= 0) ok = true;
                if (ok) arr.put(itemCancion(pos.get(k)[0], pos.get(k)[1], s));
            }
        } catch (Throwable e) {}
        return arr.toString();
    }
    // Despues de cambiar listas desde el celular: refrescar lo que se ve en el radio (sin cerrar la app)
    private void refrescarListasRadio(String n) {
        try {
            construirNombresListas();
            calcularPortadasListas();
            if (modo == 1 && carpetaAbierta != null && carpetaAbierta.esLista && n != null && n.equals(carpetaAbierta.name)) {
                ArrayList<Song> arr = new ArrayList<Song>();
                org.json.JSONArray a = listas.optJSONArray(n);
                if (a != null) for (int k = 0; k < a.length(); k++) { Song s = songPorRuta(a.optString(k)); if (s != null) arr.add(s); }
                carpetaAbierta.songs = arr; cancionesCarpeta = arr;
            }
            adapter.notifyDataSetChanged();
            actualizarHeaderLista();
        } catch (Exception e) {}
    }
    // Devuelve la cancion [c,s] leida en el hilo de la pantalla
    private Song cancionRemota(final java.util.HashMap<String,String> p) {
        final Song[] r = new Song[1];
        enUi(new java.util.concurrent.Callable<String>() { public String call() {
            int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
            if (c >= 0 && c < carpetas.size() && carpetas.get(c).songs != null && i >= 0 && i < carpetas.get(c).songs.size()) r[0] = carpetas.get(c).songs.get(i);
            else if ("1".equals(p.get("actual"))) r[0] = cancionActual();
            return "";
        }});
        return r[0];
    }
    // Busca caratulas en internet para una cancion (iTunes + Deezer) y devuelve las URLs
    private String caratulasRemoto(java.util.HashMap<String,String> p) {
        Song s = cancionRemota(p);
        org.json.JSONArray arr = new org.json.JSONArray();
        if (s == null) return arr.toString();
        String tit = p.get("t") != null ? p.get("t").trim() : (s.title != null ? s.title : nombreDe(s));
        String art = p.get("a") != null ? p.get("a").trim() : (s.artist != null && !s.artist.equals("Desconocido") ? s.artist : "");
        if (art.length() == 0 && tit.indexOf("-") >= 0) { String[] pz = tit.split("\\s*-\\s*"); if (pz.length >= 2) { art = pz[0].trim(); tit = pz[pz.length - 1].trim(); } }
        String artL = limpiarBusqueda(art), titL = limpiarBusqueda(tit);
        java.util.ArrayList<String> urls = new java.util.ArrayList<String>();
        try {
            if (artL.length() > 0 && titL.length() > 0) { urlsDeItunes(artL + " " + titL, urls); urlsDeDeezer(artL + " " + titL, urls); }
            if (urls.size() < 6 && titL.length() > 0) { urlsDeItunes(titL, urls); urlsDeDeezer(titL, urls); }
            if (urls.size() < 6 && artL.length() > 0) { urlsDeItunes(artL, urls); }
        } catch (Throwable e) {}
        java.util.LinkedHashSet<String> unicas = new java.util.LinkedHashSet<String>(urls);
        for (String u : unicas) { if (arr.length() >= 18) break; arr.put(u); }
        return arr.toString();
    }
    private ServidorWifi.Control crearControlRemoto() {
        return new ServidorWifi.Control() {
            public String apiPost(final String ruta, final String cuerpo) {
                ultimoContactoCel = System.currentTimeMillis();
                if (ruta.startsWith("/api/sync_put")) return enUi(new java.util.concurrent.Callable<String>() { public String call() throws Exception { return recibirSync(cuerpo); } });
                return "{\"ok\":false,\"msg\":\"ruta desconocida\"}";
            }
            public String paginaControl() {
                if (paginaControlCache == null) {
                    try { new java.io.File(getFilesDir(), "control_personal.html").delete(); } catch (Throwable t) {}   // ya no se usa el control mandado por WiFi
                    try {
                        java.io.InputStream in = getAssets().open("control.html");
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] b = new byte[8192]; int n;
                        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                        in.close();
                        paginaControlCache = new String(bo.toByteArray(), "UTF-8");
                    } catch (Exception e) { return null; }
                }
                return paginaControlCache;
            }
            public byte[] caratula() {
                final byte[][] r = new byte[1][];
                enUi(new java.util.concurrent.Callable<String>() { public String call() {
                    try {
                        Bitmap b = portadaActualBmp;
                        if (b == null) return "";
                        int w = b.getWidth(), h = b.getHeight(), mx = Math.max(w, h);
                        if (mx > 400) b = Bitmap.createScaledBitmap(b, w * 400 / mx, h * 400 / mx, true);
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        b.compress(Bitmap.CompressFormat.JPEG, 80, bo);
                        r[0] = bo.toByteArray();
                    } catch (Throwable e) {}
                    return "";
                }});
                return r[0];
            }
            public String api(final String ruta) {
                ultimoContactoCel = System.currentTimeMillis();   // el celular sigue conectado
                final java.util.HashMap<String,String> p = parametros(ruta);
                if (ruta.startsWith("/api/buscar")) return buscarRemoto(p.get("q"));   // en segundo plano (no congela el radio)
                if (ruta.startsWith("/api/caratulas")) return caratulasRemoto(p);     // busca en internet (no en la pantalla)
                return enUi(new java.util.concurrent.Callable<String>() { public String call() throws Exception {
                    if (ruta.startsWith("/api/estado")) return estadoJson();
                    if (ruta.startsWith("/api/sync")) return exportarSync();
                    if (ruta.startsWith("/api/cmd")) {
                        String a = p.get("a"); if (a == null) a = "";
                        if (a.equals("toggle")) toggle();
                        else if (a.equals("next")) siguiente(false);
                        else if (a.equals("prev")) anterior();
                        else if (a.equals("vol")) { int v = entero(p.get("v"), -1); if (v >= 0) { volApp = Math.max(0f, Math.min(1f, v / 100f)); aplicarVolApp(); } }
                        else if (a.equals("volup")) cambiarVolumen(true);
                        else if (a.equals("voldown")) cambiarVolumen(false);
                        else if (a.equals("aleatorio")) ciclarAleatorio();
                        else if (a.equals("modo")) ponerModoAleatorio(Math.max(0, Math.min(2, entero(p.get("m"), 0))));
                        else if (a.equals("repetir")) { repeat = (repeat == 1) ? 0 : 1; pintarRepeat(); }
                        else if (a.equals("seek")) {
                            int ms = entero(p.get("ms"), -1);
                            try { if (mp != null && prepared && ms >= 0) { mp.seekTo(Math.min(ms, mp.getDuration())); seek.setProgress(mp.getCurrentPosition()); if (analizador != null) analizador.saltoA(ms); } } catch (Exception e) {}
                        }
                        return estadoJson();
                    }
                    if (ruta.startsWith("/api/listas")) {
                        construirNombresListas();
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (String n : nombresListas) {
                            org.json.JSONArray l = listas.optJSONArray(n);
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("n", n); o.put("total", l != null ? l.length() : 0);
                            arr.put(o);
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/lista_ver")) {
                        String n = p.get("n");
                        org.json.JSONArray arr = new org.json.JSONArray();
                        org.json.JSONArray l = (n != null) ? listas.optJSONArray(n) : null;
                        if (l != null) for (int k = 0; k < l.length(); k++) {
                            Song s = songPorRuta(l.optString(k));
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("i", k);
                            o.put("id", Integer.toHexString(l.optString(k).hashCode()));
                            if (s != null) { o.put("t", s.title != null && s.title.length() > 0 ? s.title : nombreDe(s)); o.put("a", s.artist != null && !s.artist.equals("Desconocido") ? s.artist : ""); }
                            else { String pth = l.optString(k); o.put("t", pth.substring(pth.lastIndexOf('/') + 1)); o.put("a", "(no está en el USB)"); }
                            arr.put(o);
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/lista_crear")) {
                        String n = p.get("n") != null ? p.get("n").trim() : "";
                        if (n.length() == 0) return "{\"ok\":false,\"msg\":\"Escribe un nombre\"}";
                        if (listas.has(n)) return "{\"ok\":false,\"msg\":\"Ya existe una lista con ese nombre\"}";
                        listas.put(n, new org.json.JSONArray()); guardarListas(); refrescarListasRadio(n);
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/lista_agregar")) {
                        String n = p.get("n"); if (n == null || n.trim().length() == 0) return "{\"ok\":false}";
                        Song s = null;
                        if ("1".equals(p.get("actual"))) s = cancionActual();
                        else {
                            int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
                            if (c >= 0 && c < carpetas.size() && i >= 0 && i < carpetas.get(c).songs.size()) s = carpetas.get(c).songs.get(i);
                        }
                        if (s == null || s.path == null) return "{\"ok\":false,\"msg\":\"No hay canción\"}";
                        org.json.JSONArray l = listas.optJSONArray(n);
                        if (l == null) { l = new org.json.JSONArray(); listas.put(n, l); }
                        if (indiceEnArray(l, s.path) >= 0) return "{\"ok\":true,\"msg\":\"Ya estaba\"}";
                        l.put(s.path); guardarListas(); refrescarListasRadio(n); try { pintarFav(); } catch (Exception e) {}
                        return "{\"ok\":true,\"msg\":\"Agregada\"}";
                    }
                    if (ruta.startsWith("/api/lista_quitar")) {
                        String n = p.get("n"); int i = entero(p.get("i"), -1);
                        org.json.JSONArray l = (n != null) ? listas.optJSONArray(n) : null;
                        if (l != null && i >= 0 && i < l.length()) { listas.put(n, sinIndice(l, i)); guardarListas(); refrescarListasRadio(n); try { pintarFav(); } catch (Exception e) {} }
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/lista_borrar")) {
                        String n = p.get("n");
                        if (n == null) return "{\"ok\":false}";
                        if (n.equals("Favoritas")) listas.put(n, new org.json.JSONArray());   // Favoritas no se borra: se vacia
                        else listas.remove(n);
                        guardarListas(); refrescarListasRadio(n); try { pintarFav(); } catch (Exception e) {}
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/lista_tocar")) {
                        String n = p.get("n"); int i = entero(p.get("i"), 0);
                        org.json.JSONArray l = (n != null) ? listas.optJSONArray(n) : null;
                        ArrayList<Song> arr = new ArrayList<Song>(); Song sel = null;
                        if (l != null) for (int k = 0; k < l.length(); k++) { Song s = songPorRuta(l.optString(k)); if (s != null) { arr.add(s); if (k == i) sel = s; } }
                        if (!arr.isEmpty()) reproducirLista(arr, sel != null ? sel : arr.get(0));
                        return estadoJson();
                    }
                    if (ruta.startsWith("/api/caratula_aplicar")) {
                        Song s = null;
                        int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
                        if (c >= 0 && c < carpetas.size() && i >= 0 && i < carpetas.get(c).songs.size()) s = carpetas.get(c).songs.get(i);
                        String url = p.get("url");
                        if (s == null || url == null || !url.startsWith("http")) return "{\"ok\":false}";
                        String tit = p.get("t") != null && p.get("t").trim().length() > 0 ? p.get("t").trim() : (s.title != null ? s.title : "");
                        String art = p.get("a") != null ? p.get("a").trim() : (s.artist != null ? s.artist : "");
                        aplicarCaratula(s, url, tit, art);
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/nombre")) {
                        Song s = null;
                        int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
                        if (c >= 0 && c < carpetas.size() && i >= 0 && i < carpetas.get(c).songs.size()) s = carpetas.get(c).songs.get(i);
                        String tit = p.get("t") != null ? p.get("t").trim() : "";
                        if (s == null || tit.length() == 0) return "{\"ok\":false,\"msg\":\"Falta el nombre\"}";
                        guardarNombre(s, tit, p.get("a") != null ? p.get("a").trim() : "");
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/destinos")) {
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (int k = 0; k < carpetas.size(); k++) {
                            Carpeta cc = carpetas.get(k);
                            if (cc.esLista || cc == carpetaBusqueda || cc.path == null) continue;
                            org.json.JSONObject o = new org.json.JSONObject(); o.put("c", k); o.put("n", cc.name); arr.put(o);
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/borrar_ids")) {
                        // borrar VARIAS canciones de una vez (las que se seleccionaron en el celular)
                        String ids = p.get("ids"); if (ids == null) ids = "";
                        final java.util.HashSet<String> pedidos = new java.util.HashSet<String>();
                        for (String x : ids.split(",")) if (x.trim().length() > 0) pedidos.add(x.trim());
                        final int[] res = { 0, 0 };
                        final java.util.concurrent.CountDownLatch fin = new java.util.concurrent.CountDownLatch(1);
                        runOnUiThread(new Runnable(){ public void run(){
                            try {
                                java.util.LinkedHashMap<String, Song> porId = new java.util.LinkedHashMap<String, Song>();
                                for (int k = 0; k < carpetas.size(); k++) {
                                    Carpeta cc = carpetas.get(k); if (cc == null || cc.songs == null) continue;
                                    for (Song x : cc.songs) { if (x == null || x.path == null) continue; String id = Integer.toHexString(x.path.hashCode()); if (pedidos.contains(id) && !porId.containsKey(id)) porId.put(id, x); }
                                }
                                for (Song x : porId.values()) { if (borrarDesdeCelular(x, false)) res[0]++; else res[1]++; }
                                res[1] += pedidos.size() - porId.size();
                                if (res[0] > 0) Toast.makeText(MainActivity.this, "Borradas desde el celular: " + res[0], Toast.LENGTH_SHORT).show();
                            } catch (Throwable t) {}
                            fin.countDown();
                        }});
                        try { fin.await(20, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable t) {}
                        return "{\"ok\":true,\"borradas\":" + res[0] + ",\"fallas\":" + res[1] + "}";
                    }
                    if (ruta.startsWith("/api/borrar")) {
                        // borrar una cancion del USB desde el celular
                        int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
                        if (c < 0 || c >= carpetas.size() || i < 0 || i >= carpetas.get(c).songs.size()) return "{\"ok\":false,\"msg\":\"No se encontró la canción\"}";
                        final Song sb = carpetas.get(c).songs.get(i);
                        final boolean[] res = { false };
                        final java.util.concurrent.CountDownLatch fin = new java.util.concurrent.CountDownLatch(1);
                        runOnUiThread(new Runnable(){ public void run(){ try { res[0] = borrarDesdeCelular(sb); } catch (Throwable t) {} fin.countDown(); } });
                        try { fin.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable t) {}
                        return res[0] ? "{\"ok\":true}" : "{\"ok\":false,\"msg\":\"No se pudo borrar (¿USB de solo lectura?)\"}";
                    }
                    if (ruta.startsWith("/api/mover")) {
                        int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1), d = entero(p.get("d"), -1);
                        if (c < 0 || c >= carpetas.size() || i < 0 || i >= carpetas.get(c).songs.size() || d < 0 || d >= carpetas.size()) return "{\"ok\":false}";
                        Carpeta dest = carpetas.get(d);
                        if (dest.esLista || dest.path == null || d == c) return "{\"ok\":false,\"msg\":\"Esa carpeta no sirve\"}";
                        moverArchivo(carpetas.get(c).songs.get(i), dest);
                        return "{\"ok\":true}";
                    }
                    if (ruta.startsWith("/api/carpetas")) {
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (int i = 0; i < carpetas.size(); i++) {
                            Carpeta c = carpetas.get(i);
                            if (c.esLista || c.songs == null || c.songs.isEmpty()) continue;
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("c", i); o.put("n", c.name); o.put("total", c.songs.size());
                            arr.put(o);
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/canciones")) {
                        int c = entero(p.get("c"), -1);
                        org.json.JSONArray arr = new org.json.JSONArray();
                        if (c >= 0 && c < carpetas.size()) {
                            ArrayList<Song> ls = carpetas.get(c).songs;
                            for (int i = 0; i < ls.size(); i++) arr.put(itemCancion(c, i, ls.get(i)));
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/buscar")) {
                        String q = limpiarTexto(p.get("q") != null ? p.get("q") : "");
                        org.json.JSONArray arr = new org.json.JSONArray();
                        if (q.length() == 0) return arr.toString();
                        String[] palabras = q.split(" ");
                        String qJunto = q.replace(" ", "");
                        for (int ci = 0; ci < carpetas.size() && arr.length() < 100; ci++) {
                            Carpeta c = carpetas.get(ci);
                            if (c.esLista || c == carpetaBusqueda || c.songs == null) continue;
                            for (int i = 0; i < c.songs.size() && arr.length() < 100; i++) {
                                Song s = c.songs.get(i);
                                if (s.buscable == null) {
                                    s.buscable = limpiarTexto((s.title != null ? s.title : "") + " " + (s.artist != null ? s.artist : "") + " " + (s.album != null ? s.album : "") + " " + nombreDe(s));
                                    s.buscableJunto = s.buscable.replace(" ", "");
                                }
                                boolean todas = true;
                                for (String w : palabras) { if (w.length() > 0 && s.buscable.indexOf(w) < 0) { todas = false; break; } }
                                if (!todas && qJunto.length() >= 2 && s.buscableJunto.indexOf(qJunto) >= 0) todas = true;
                                if (todas) arr.put(itemCancion(ci, i, s));
                            }
                        }
                        return arr.toString();
                    }
                    if (ruta.startsWith("/api/tocar")) {
                        int c = entero(p.get("c"), -1), i = entero(p.get("s"), -1);
                        if (c >= 0 && c < carpetas.size()) {
                            ArrayList<Song> ls = carpetas.get(c).songs;
                            if (i >= 0 && i < ls.size()) {
                                Song sel = ls.get(i);
                                if ("1".equals(p.get("artista"))) {
                                    ArrayList<Song> delArtista = new ArrayList<Song>();
                                    String an = norm(sel.artist != null ? sel.artist : "");
                                    for (Carpeta cc : carpetas) {
                                        if (cc.esLista || cc == carpetaBusqueda || cc.songs == null) continue;
                                        for (Song x : cc.songs) if (x.artist != null && norm(x.artist).equals(an)) delArtista.add(x);
                                    }
                                    if (delArtista.isEmpty() || an.length() == 0) reproducirLista(cancionesDeLaCarpetaDe(sel), sel);
                                    else reproducirLista(delArtista, sel);
                                } else {
                                    reproducirLista(new ArrayList<Song>(ls), sel);   // sigue en el orden de esa carpeta
                                }
                            }
                        }
                        return estadoJson();
                    }
                    return "{}";
                }});
            }
        };
    }
    // Genera un código QR (sin internet) con la dirección para conectarse
    private Bitmap generarQR(String texto, int size) {
        try {
            com.google.zxing.qrcode.QRCodeWriter writer = new com.google.zxing.qrcode.QRCodeWriter();
            java.util.Hashtable<com.google.zxing.EncodeHintType, Object> hints = new java.util.Hashtable<com.google.zxing.EncodeHintType, Object>();
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            com.google.zxing.common.BitMatrix bm = writer.encode(texto, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints);
            int[] px = new int[size * size];
            for (int y = 0; y < size; y++) {
                int off = y * size;
                for (int x = 0; x < size; x++) px[off + x] = bm.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
            }
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565);
            bmp.setPixels(px, 0, size, 0, 0, size, size);
            return bmp;
        } catch (Throwable e) { return null; }
    }
    // IP del radio en la red WiFi (IPv4 no local)
    private String ipWifi() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                java.net.NetworkInterface ni = ifaces.nextElement();
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        String ip = a.getHostAddress();
                        if (ip != null && !ip.startsWith("127")) return ip;
                    }
                }
            }
        } catch (Exception e) {}
        return null;
    }

    private void pedirFoco() {
        // Si hay un video abierto, cerrarlo para que no suenen los dos a la vez
        try { View pv = findViewById(R.id.paneVideo); if (pv != null && pv.getVisibility() == View.VISIBLE) cerrarVideo(); } catch (Exception e) {}
        try { am.requestAudioFocus(focoListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN); } catch (Exception e) {}
        try { if (mbCn != null) am.registerMediaButtonEventReceiver(mbCn); } catch (Exception e) {}
    }
    // volante: el radio a veces manda la misma tecla 2 veces (o repetida si se deja apretada).
    // Se acepta una sola por toque: si llega otra igual en menos de 0.3 s, se ignora (el doble toque del usuario si cuenta).
    private long ultimaTeclaT = 0; private int ultimaTeclaGrupo = -1;
    private static int grupoTecla(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_NEXT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: return 1;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: case KeyEvent.KEYCODE_MEDIA_REWIND: return 2;
            default: return 3;
        }
    }
    public void manejarTeclaMedia(int code) { manejarTeclaMedia(code, 0L, "?"); }
    private TextView txtRegVolante = null;
    private void mostrarRegistroVolante() {
        try {
            android.widget.LinearLayout sec = (android.widget.LinearLayout) findViewById(R.id.secReproduccion);
            if (txtRegVolante == null) {
                float d = getResources().getDisplayMetrics().density;
                TextView t = new TextView(this);
                t.setText("BOTONES DEL VOLANTE (últimos toques)"); t.setTextColor(accent); t.setTextSize(13); t.setTypeface(null, android.graphics.Typeface.BOLD);
                t.setPadding(0, (int) (18 * d), 0, (int) (6 * d));
                sec.addView(t);
                txtRegVolante = new TextView(this);
                txtRegVolante.setTextColor(0xFFB8B8C6); txtRegVolante.setTextSize(12); txtRegVolante.setTypeface(android.graphics.Typeface.MONOSPACE);
                txtRegVolante.setBackgroundColor(0xFF1C1C26); txtRegVolante.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
                sec.addView(txtRegVolante);
            }
            StringBuilder sb = new StringBuilder();
            for (String l : registroVolante) sb.append(l).append('\n');
            txtRegVolante.setText(sb.length() > 0 ? sb.toString().trim() : "Toca siguiente o anterior en el volante y vuelve aquí: se ve cada señal que manda el radio.");
        } catch (Throwable e) {}
    }
    // downTime = momento en que se apreto el boton. Si la MISMA apretada llega dos veces
    // (por la pantalla y por el aviso del sistema), trae el mismo downTime: la copia se ignora.
    private long ultimoDown = -1;
    private final java.util.ArrayList<String> registroVolante = new java.util.ArrayList<String>();
    private void anotarVolante(int code, String origen, String que) {
        try {
            String n = code == KeyEvent.KEYCODE_MEDIA_NEXT ? "SIGUIENTE" : code == KeyEvent.KEYCODE_MEDIA_PREVIOUS ? "ANTERIOR"
                : code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ? "ADELANTAR" : code == KeyEvent.KEYCODE_MEDIA_REWIND ? "RETROCEDER" : ("tecla " + code);
            String h = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date());
            registroVolante.add(0, h + "  " + n + "  (" + origen + ")  " + que);
            while (registroVolante.size() > 12) registroVolante.remove(registroVolante.size() - 1);
        } catch (Throwable e) {}
    }
    public void manejarTeclaMedia(int code, long downTime, String origen) {
        long ahora = android.os.SystemClock.uptimeMillis();
        int g = grupoTecla(code);
        if (g == ultimaTeclaGrupo && downTime > 0 && downTime == ultimoDown) { anotarVolante(code, origen, "copia de la misma apretada: ignorada"); return; }
        if (g == ultimaTeclaGrupo && ahora - ultimaTeclaT < 200) { anotarVolante(code, origen, "llego pegada (" + (ahora - ultimaTeclaT) + " ms): ignorada"); return; }
        anotarVolante(code, origen, "OK" + (ultimaTeclaT > 0 && g == ultimaTeclaGrupo ? " (+" + (ahora - ultimaTeclaT) + " ms)" : ""));
        ultimaTeclaGrupo = g; ultimaTeclaT = ahora; if (downTime > 0) ultimoDown = downTime;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                siguiente(false); break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                anterior(); break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                toggle(); break;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                try { if (mp != null && prepared && mp.isPlaying()) { mp.pause(); pintarPlay(false); } } catch (Exception e) {}
                break;
        }
    }
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        // conectado al radio: los botones de volumen del celular suben/bajan el RADIO
        if (modoRadio && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            radioCmd(keyCode == KeyEvent.KEYCODE_VOLUME_UP ? "/api/cmd?a=volup" : "/api/cmd?a=voldown"); return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_NEXT: case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (e != null && e.getRepeatCount() > 0) return true;   // tecla dejada apretada: no saltar canciones
                manejarTeclaMedia(keyCode, e != null ? e.getDownTime() : 0L, "pantalla"); return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    private boolean shuffle = false;
    private boolean optEqFino = true;   // ecualizador de 16 bits (natural). Si el radio se traba, se apaga en Ajustes
    private int repeat = 0;
    private boolean prepared = false;
    private boolean noAutoStart = false;
    private boolean yaRestaurado = false;   // para restaurar la última canción solo una vez al abrir
    private int posGuardadaMs = 0;          // posición donde iba la última canción
    private int animDir = 0;   // 1 siguiente, -1 anterior, 0 sin animación

    private ImageView imgArt;
    private ImageView imgArtBg;
    private View artScrim;
    private TextView txtTitle, txtArtist, txtCur, txtDur, txtCount;
    private TextView txtNombreGrande;
    private SeekBar seek;
    private ImageButton btnPlay, btnPrev, btnNext;
    private Button btnShuffle, btnRepeat, btnEq;
    private ListView list;
    private SongAdapter adapter;
    private View paneReproduciendo, paneLista;
    private Button btnAbrirLista, btnVolver;
    // Ajustes
    private View paneAjustes, paneExplorar;
    private boolean optAuto = false, optEmbed = true, optAutoDetectar = true;
    private String carpetaVinculada = null;
    // Cachés con LÍMITE: guardan solo las últimas y botan las viejas (evita que el radio se quede sin memoria)
    private final java.util.LinkedHashMap<String, byte[]> artCache =
        new java.util.LinkedHashMap<String, byte[]>(16, 0.75f, false) {
            protected boolean removeEldestEntry(java.util.Map.Entry<String, byte[]> e) { return size() > 40; }
        };
    private final java.util.LinkedHashMap<String, android.graphics.Bitmap> portadas =
        new java.util.LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, false) {
            protected boolean removeEldestEntry(java.util.Map.Entry<String, android.graphics.Bitmap> e) { return size() > 150; }
        };
    // Carátulas candidatas por canción (para poder cambiar a otra distinta con cada búsqueda)
    private final java.util.LinkedHashMap<String, java.util.ArrayList<String>> candidatosArt =
        new java.util.LinkedHashMap<String, java.util.ArrayList<String>>(16, 0.75f, false) {
            protected boolean removeEldestEntry(java.util.Map.Entry<String, java.util.ArrayList<String>> e) { return size() > 30; }
        };
    private final java.util.HashMap<String, Integer> indiceArt = new java.util.HashMap<String, Integer>();
    private ListView listExplorar;
    private android.widget.ArrayAdapter<String> expAdapter;
    private final ArrayList<String> expItems = new ArrayList<String>();
    private final ArrayList<File> expDirs = new ArrayList<File>();
    private File expActual = null;
    private EditText etBuscarRef = null;
    private EditText tecladoActivo = null;              // campo donde escribe el teclado (busqueda o dialogos)
    private android.widget.PopupWindow tecladoPop = null;
    private android.widget.TextView tecladoPreview = null;
    private final Runnable busquedaPendiente = new Runnable(){ public void run(){ try { filtrarBusqueda(busquedaTexto); } catch (Exception e) {} } };
    private String busquedaTexto = "";
    private View tecladoPanel = null;
    private boolean tecladoMayus = false;
    private boolean expEnRaices = false;   // true = mostrando lista de unidades (USB, interno)
    // Listas de reproducción
    private org.json.JSONObject listas = new org.json.JSONObject();  // nombre -> [rutas]
    private int tab = 0;   // 0 = carpetas, 1 = mis listas
    private boolean enBusqueda = false;
    private String rutaActualCache = null;   // caché de la canción que suena (para pintar rápido la lista)
    private Carpeta carpetaBusqueda;
    private final ArrayList<Song> videos = new ArrayList<Song>();
    private final java.util.HashSet<String> vistosVideo = new java.util.HashSet<String>();
    private final ArrayList<String> nombresListas = new ArrayList<String>();
    // Opciones extra
    private String optCalidad = "alta", optTema = "ambar", optOrden = "nombre";
    private boolean optResume = true, optAutoplay = false, optPausaUsb = false, optPantalla = false, optVolArranque = false;
    private static boolean volYaAplicado = false;  // estático: sobrevive a recrear la app (cámara), se reinicia al matar el proceso (arranque real)
    private int accent = 0xFFFFB020;
    private android.os.PowerManager.WakeLock wakeCpu = null;
    private android.content.BroadcastReceiver usbReceiver = null;
    private android.content.BroadcastReceiver netReceiver = null;
    private android.database.ContentObserver volObserver = null;
    private boolean descargaEnCurso = false;
    private VisualizerView vizBg = null;
    private EqNombreView eqNombre = null;
    private DiscoView discoView = null;
    private android.widget.ImageView discoImg = null;
    private android.graphics.Bitmap discoBmpCache = null;
    private String discoCacheKey = null;
    private boolean discoAnimando = false;
    private float anguloDisco = 0f;

    // ---- Letras ----
    private android.widget.TextView letrasTexto = null, letrasAviso = null, letraOffLbl = null;
    private android.view.View letrasDim = null, letraCtrl = null;
    private java.util.ArrayList<Long> letraTiempos = new java.util.ArrayList<Long>();
    private java.util.ArrayList<String> letraLineas = new java.util.ArrayList<String>();
    private boolean letraSync = false;
    private String letraPlain = null;
    private double letraOffset = 0;
    private String letraSongPath = null;
    private int letraUltimaIdx = -2;
    private Object letraLock = new Object();
    private Bitmap portadaActualBmp = null;
    private ParticlesView particles = null;
    private boolean efectosOn = true;
    private int efectoModo = 5;   // solo 2 efectos: 5=Ecualizador con carátula, 6=Disco girando
    private Visualizer visualizer = null;

    private final Handler handler = new Handler();
    private SharedPreferences prefs;

    private short[] eqLevels = null;
    private boolean eqEnabled = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instalarConscrypt();  // TLS moderno dentro de la app (para el radio viejo)
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        esCelular = Build.VERSION.SDK_INT >= 23;
        try { ServidorWifi.apkPropio = new java.io.File(getApplicationInfo().sourceDir); ServidorWifi.nombreApk = "SonidoJFV_" + VERSION_RADIO + ".apk"; } catch (Throwable t) {}
        prefs = getSharedPreferences("sonido", MODE_PRIVATE);
        // si nunca se escogio: el radio (Android 4.2) es "radio" y el celular es "control"
        modoControl = "control".equals(prefs.getString("modoApp", esCelular ? "control" : "radio"));
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        activo = this;
        mbCn = new ComponentName(getPackageName(), MediaButtonReceiver.class.getName());
        try { am.registerMediaButtonEventReceiver(mbCn); } catch (Exception e) {}

        imgArt = (ImageView) findViewById(R.id.art);
        imgArtBg = (ImageView) findViewById(R.id.artBg);
        artScrim = findViewById(R.id.artScrim);
        txtNombreGrande = (TextView) findViewById(R.id.txtNombreGrande);
        txtTitle = (TextView) findViewById(R.id.title);
        txtArtist = (TextView) findViewById(R.id.artist);
        txtCur = (TextView) findViewById(R.id.tCur);
        txtDur = (TextView) findViewById(R.id.tDur);
        txtCount = (TextView) findViewById(R.id.count);
        seek = (SeekBar) findViewById(R.id.seek);
        btnPlay = (ImageButton) findViewById(R.id.btnPlay);
        btnPrev = (ImageButton) findViewById(R.id.btnPrev);
        btnNext = (ImageButton) findViewById(R.id.btnNext);
        btnShuffle = (Button) findViewById(R.id.btnShuffle);
        btnRepeat = (Button) findViewById(R.id.btnRepeat);
        btnEq = (Button) findViewById(R.id.btnEq);
        list = (ListView) findViewById(R.id.list);
        paneReproduciendo = findViewById(R.id.paneReproduciendo);
        paneLista = findViewById(R.id.paneLista);
        btnAbrirLista = (Button) findViewById(R.id.btnAbrirLista);
        btnVolver = (Button) findViewById(R.id.btnVolver);

        btnAbrirLista.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarLista(true); }});
        btnVolver.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ atrasEnLista(); }});
        // acceso directo al control del celular: enciende el control y muestra el QR (sin entrar a Ajustes)
        findViewById(R.id.btnControlWifi).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ alternarServidorWifi(); pintarBotonControl(); }});
        pintarBotonControl();
        Button btnReproCarpeta = (Button) findViewById(R.id.btnReproCarpeta);
        Button btnAleatCarpeta = (Button) findViewById(R.id.btnAleatCarpeta);
        btnReproCarpeta.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ reproducirCarpeta(false); }});
        btnAleatCarpeta.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ reproducirCarpeta(true); }});

        // ---- Ajustes ----
        paneAjustes = findViewById(R.id.paneAjustes);
        paneExplorar = findViewById(R.id.paneExplorar);
        listExplorar = (ListView) findViewById(R.id.listExplorar);
        optAuto = prefs.getBoolean("optAuto", true);
        optEmbed = prefs.getBoolean("optEmbed", true);
        optAutoDetectar = prefs.getBoolean("autoDetectar", true);
        carpetaVinculada = prefs.getString("carpetaVinc", null);
        optCalidad = prefs.getString("calidad", "alta");
        optTema = prefs.getString("tema", "ambar");
        optOrden = prefs.getString("orden", "nombre");
        optResume = prefs.getBoolean("resume", true);
        optAutoplay = prefs.getBoolean("autoplay2", false);
        optPausaUsb = prefs.getBoolean("pausaUsb", false);
        optPantalla = prefs.getBoolean("pantalla", false);
        optVolArranque = prefs.getBoolean("volArranque2", false);
        efectosOn = prefs.getBoolean("efectos", true);
        efectoModo = prefs.getInt("efectoModo2", 5);
        if (efectoModo != 4 && efectoModo != 5 && efectoModo != 6 && efectoModo != 7) efectoModo = 5;   // 4 efectos permitidos

        aplicarTema();

        findViewById(R.id.btnAjustes).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarPane(2); }});

        final CheckBox chkAuto = (CheckBox) findViewById(R.id.chkAuto);
        final CheckBox chkEmbed = (CheckBox) findViewById(R.id.chkEmbed);
        chkAuto.setChecked(optAuto); chkEmbed.setChecked(optEmbed);
        chkAuto.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optAuto=c; prefs.edit().putBoolean("optAuto",c).apply(); }});
        chkEmbed.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optEmbed=c; prefs.edit().putBoolean("optEmbed",c).apply(); }});
        findViewById(R.id.btnVincular).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirExplorador(); }});
        // MENU DE AJUSTES (Forma 2): boton atras + filas de categorias
        findViewById(R.id.btnCerrarAjustes).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            if (enSeccionAjustes) mostrarMenuAjustes(); else mostrarPane(0);
        }});
        findViewById(R.id.filaMusica).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirSeccionAjustes(R.id.secMusica, "Música"); }});
        findViewById(R.id.filaCaratulas).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirSeccionAjustes(R.id.secCaratulas, "Carátulas"); }});
        findViewById(R.id.filaApariencia).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirSeccionAjustes(R.id.secApariencia, "Apariencia"); }});
        findViewById(R.id.filaReproduccion).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirSeccionAjustes(R.id.secReproduccion, "Reproducción"); mostrarRegistroVolante(); }});
        findViewById(R.id.filaWifi).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirSeccionAjustes(R.id.secWifi, "Celular por WiFi"); }});
        findViewById(R.id.btnModoRep).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ cambiarModoApp(false); }});
        findViewById(R.id.btnModoCtl).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ cambiarModoApp(true); }});
        findViewById(R.id.filaReconectar).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            boolean on = !prefs.getBoolean("reconectarAuto", true); prefs.edit().putBoolean("reconectarAuto", on).apply();
            try { ((android.widget.CheckBox) findViewById(R.id.chkReconectar)).setChecked(on); } catch (Throwable t) {}
            Toast.makeText(MainActivity.this, on ? "Se reconecta solo al volver el WiFi" : "Reconectar solo: apagado", Toast.LENGTH_SHORT).show();
        }});
        findViewById(R.id.filaVersiones).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarVersiones(); }});
        findViewById(R.id.filaDesenlazar).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ desenlazarRadio(); }});
        findViewById(R.id.filaRadioCel).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirVinculoRadio(); }});
        findViewById(R.id.filaGuia).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarGuia(); }});
        // GUIA DE INICIO: sale sola solo la primera vez
        if (!prefs.getBoolean("guiaVista", false)) handler.postDelayed(new Runnable(){ public void run(){ mostrarGuia(); } }, 600);
        findViewById(R.id.btnDetectarUsb).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            detectarYEnfocarUsb();
        }});
        findViewById(R.id.btnDesvincular).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ carpetaVinculada=null; prefs.edit().remove("carpetaVinc").apply(); pintarAjustes(); escanearMusica(); }});
        findViewById(R.id.btnDescargarArt).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ descargarFaltantes(); }});
        findViewById(R.id.btnWifi).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarQrUnico(false); }});
        findViewById(R.id.btnWifiApp).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarQrUnico(true); }});
        ((android.widget.CompoundButton) findViewById(R.id.swWifi)).setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){
            if (pintandoWifi) return;
            if (c) { if (!iniciarServidorWifi()) Toast.makeText(MainActivity.this, "No se pudo encender el control", Toast.LENGTH_LONG).show(); }
            else apagarServidorWifi();
            pintarEstadoWifi();
        }});
        findViewById(R.id.btnCancelarExplorar).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarPane(2); }});
        findViewById(R.id.btnUsarCarpeta).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ usarCarpeta(); }});

        expAdapter = new android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, expItems);
        listExplorar.setAdapter(expAdapter);
        listExplorar.setOnItemClickListener(new AdapterView.OnItemClickListener(){ public void onItemClick(AdapterView<?> p, View v, int position, long idd){ navegarExplorador(position); }});

        // ---- Listas de reproducción ----
        try { listas = new org.json.JSONObject(prefs.getString("listas", "{}")); } catch (Exception e) { listas = new org.json.JSONObject(); }
        if (!listas.has("Favoritas")) { try { listas.put("Favoritas", new org.json.JSONArray()); } catch (Exception e) {} }
        findViewById(R.id.tabCarpetas).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ setTab(0); }});
        findViewById(R.id.tabListas).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ setTab(1); }});
        findViewById(R.id.tabVideos).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ setTab(2); }});
        findViewById(R.id.btnCerrarVideo).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ cerrarVideo(); }});
        findViewById(R.id.btnFav).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ toggleFav(); }});
        findViewById(R.id.btnMasLista).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarMasLista(); }});
        findViewById(R.id.btnBorrarActual).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ borrarCancionActual(); }});
        final GestureDetector gestos = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            public boolean onDown(MotionEvent e) { return true; }
            long ultimoDeslizar = 0;
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                if (e1.getPointerCount() > 1 || e2.getPointerCount() > 1) return false;   // con dos dedos no cambia
                float dens = getResources().getDisplayMetrics().density;
                float ancho = imgArt.getWidth() > 0 ? imgArt.getWidth() : 600 * dens;
                float dx = e2.getX() - e1.getX(), dy = e2.getY() - e1.getY();
                long ahora = android.os.SystemClock.uptimeMillis();
                // menos sensible: hay que deslizar de verdad (casi un tercio de la pantalla), derecho y con ganas
                boolean largo = Math.abs(dx) > Math.max(160 * dens, ancho * 0.3f);
                boolean derecho = Math.abs(dx) > Math.abs(dy) * 2.5f;
                boolean rapido = Math.abs(vx) > 700 * dens;
                if (largo && derecho && rapido && ahora - ultimoDeslizar > 900) {
                    ultimoDeslizar = ahora;
                    if (dx > 0) anterior(); else siguiente(false);
                    return true;
                }
                return false;
            }
        });
        imgArt.setOnTouchListener(new View.OnTouchListener() {
            long ultimoTap = 0; int toques = 0; Runnable longP; float dx, dy;
            public boolean onTouch(View v, MotionEvent e) {
                gestos.onTouchEvent(e);
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = e.getX(); dy = e.getY();
                        longP = new Runnable(){ public void run(){ toques = 0; cambiarCaratula(); } };
                        handler.postDelayed(longP, 700);  // mantener presionado = editar nombre
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (longP != null && (Math.abs(e.getX() - dx) > 30 || Math.abs(e.getY() - dy) > 30)) { handler.removeCallbacks(longP); longP = null; }
                        break;
                    case MotionEvent.ACTION_UP:
                        if (longP != null) { handler.removeCallbacks(longP); longP = null; }
                        long ahora = System.currentTimeMillis();
                        if (Math.abs(e.getX() - dx) > 30 || Math.abs(e.getY() - dy) > 30) { toques = 0; break; }   // fue un deslizamiento, no un toque
                        if (ahora - ultimoTap < 700) toques++; else toques = 1;
                        ultimoTap = ahora;
                        if (toques >= 4) { toques = 0; buscarCaratulaDirecto(); }  // 4 toques = buscar directo (sin teclado)
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        if (longP != null) { handler.removeCallbacks(longP); longP = null; }
                        break;
                }
                return true;
            }
        });

        // ---- Efectos (partículas + anillos) ----
        vizBg = (VisualizerView) findViewById(R.id.vizBg);
        if (vizBg != null) { vizBg.setTipo(1); vizBg.setColor(accent); }
        eqNombre = (EqNombreView) findViewById(R.id.eqNombre);
        if (eqNombre != null) eqNombre.setColor(accent);   // color VIVO del tema (mamey), no amarillo palido
        discoView = (DiscoView) findViewById(R.id.discoView);
        discoImg = (android.widget.ImageView) findViewById(R.id.discoImg);
        letrasTexto = (android.widget.TextView) findViewById(R.id.letrasTexto);
        letrasAviso = (android.widget.TextView) findViewById(R.id.letrasAviso);
        letrasDim = findViewById(R.id.letrasDim);
        letraCtrl = findViewById(R.id.letraCtrl);
        letraOffLbl = (android.widget.TextView) findViewById(R.id.letraOff);
        try {
            findViewById(R.id.btnLetraMenos).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ ajustarLetraOffset(-0.5); } });
            findViewById(R.id.btnLetraMas).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ ajustarLetraOffset(0.5); } });
        } catch (Exception e) {}

        particles = (ParticlesView) findViewById(R.id.particulas);
        if (particles != null) particles.setColor(accent);
        findViewById(R.id.btnVis).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            // 4 efectos: 5=Ecualizador, 6=Disco girando, 7=Letras, 4=Sin efectos
            if (efectoModo == 5) efectoModo = 6;
            else if (efectoModo == 6) efectoModo = 7;
            else if (efectoModo == 7) efectoModo = 4;
            else efectoModo = 5;
            prefs.edit().putInt("efectoModo2", efectoModo).apply();
            aplicarEfectos();
            String txt = (efectoModo == 6) ? "Disco girando" : (efectoModo == 7 ? "Letras" : (efectoModo == 4 ? "Sin efectos" : "Ecualizador con carátula"));
            Toast.makeText(MainActivity.this, txt, Toast.LENGTH_SHORT).show();
        }});
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener(){
            public boolean onItemLongClick(AdapterView<?> p, View v, int position, long id){
                if (modo == 1 && carpetaAbierta != null && carpetaAbierta.esLista) { quitarDeListaActual(position); return true; }
                if (modo == 1 && carpetaAbierta != null && !carpetaAbierta.esLista) { opcionesCancion(position); return true; }
                if (modo == 0 && tab == 1) { opcionesLista(position); return true; }
                if (modo == 0 && tab == 2) { opcionesVideo(position); return true; }
                return false;
            }
        });

        // ---- Ajustes extra ----
        final CheckBox chkResume = (CheckBox) findViewById(R.id.chkResume);
        final CheckBox chkAutoplay = (CheckBox) findViewById(R.id.chkAutoplay);
        final CheckBox chkPausaUsb = (CheckBox) findViewById(R.id.chkPausaUsb);
        final CheckBox chkPantalla = (CheckBox) findViewById(R.id.chkPantalla);
        final CheckBox chkEqFino = (CheckBox) findViewById(R.id.chkEqFino);
        optEqFino = prefs.getBoolean("eqFino", true); chkEqFino.setChecked(optEqFino);
        chkEqFino.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){
            optEqFino = c; prefs.edit().putBoolean("eqFino", c).apply();
            if (c) { Song sc = cancionActual(); if (sc != null && prepared) iniciarAnalizador(sc.path); } else detenerAnalizador();
        }});
        final CheckBox chkWifiAuto = (CheckBox) findViewById(R.id.chkWifiAuto);
        chkWifiAuto.setChecked(prefs.getBoolean("wifiAuto", true));
        chkWifiAuto.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){
            prefs.edit().putBoolean("wifiAuto", c).apply();
            if (c) iniciarServidorWifi();
        }});
        // ENCENDER SOLO: el control del celular arranca al abrir la app (sin entrar a Ajustes)
        handler.postDelayed(new Runnable(){ public void run(){
            try { if (!modoControl && prefs.getBoolean("wifiAuto", true)) iniciarServidorWifi(); } catch (Throwable e) {}
        }}, 3000);
        handler.postDelayed(vigilaControl, 5000);   // volumen vuelve al 100% si se pierde el celular
        final CheckBox chkVolArranque = (CheckBox) findViewById(R.id.chkVolArranque);
        final CheckBox chkAutoDetectar = (CheckBox) findViewById(R.id.chkAutoDetectar);
        chkResume.setChecked(optResume); chkAutoplay.setChecked(optAutoplay); chkPausaUsb.setChecked(optPausaUsb); chkPantalla.setChecked(optPantalla);
        chkVolArranque.setChecked(optVolArranque);
        chkAutoDetectar.setChecked(optAutoDetectar);
        chkAutoDetectar.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optAutoDetectar=c; prefs.edit().putBoolean("autoDetectar",c).apply(); }});
        chkVolArranque.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optVolArranque=c; prefs.edit().putBoolean("volArranque2",c).apply(); }});
        chkResume.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optResume=c; prefs.edit().putBoolean("resume",c).apply(); }});
        chkAutoplay.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optAutoplay=c; prefs.edit().putBoolean("autoplay2",c).apply(); }});
        chkPausaUsb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optPausaUsb=c; prefs.edit().putBoolean("pausaUsb",c).apply(); }});
        chkPantalla.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener(){ public void onCheckedChanged(CompoundButton b, boolean c){ optPantalla=c; prefs.edit().putBoolean("pantalla",c).apply(); aplicarPantalla(); }});

        View.OnClickListener calCl = new View.OnClickListener(){ public void onClick(View v){
            if(v.getId()==R.id.calNormal) optCalidad="normal"; else if(v.getId()==R.id.calMaxima) optCalidad="maxima"; else optCalidad="alta";
            prefs.edit().putString("calidad",optCalidad).apply(); pintarSegCalidad(); }};
        findViewById(R.id.calNormal).setOnClickListener(calCl); findViewById(R.id.calAlta).setOnClickListener(calCl); findViewById(R.id.calMaxima).setOnClickListener(calCl);

        View.OnClickListener ordCl = new View.OnClickListener(){ public void onClick(View v){
            if(v.getId()==R.id.ordArtista) optOrden="artista"; else if(v.getId()==R.id.ordFecha) optOrden="fecha"; else optOrden="nombre";
            prefs.edit().putString("orden",optOrden).apply(); pintarSegOrden(); reordenar(); }};
        findViewById(R.id.ordNombre).setOnClickListener(ordCl); findViewById(R.id.ordArtista).setOnClickListener(ordCl); findViewById(R.id.ordFecha).setOnClickListener(ordCl);

        View.OnClickListener temaCl = new View.OnClickListener(){ public void onClick(View v){
            if(v.getId()==R.id.temaAzul) optTema="azul"; else if(v.getId()==R.id.temaRojo) optTema="rojo"; else if(v.getId()==R.id.temaVerde) optTema="verde"; else optTema="ambar";
            prefs.edit().putString("tema",optTema).apply(); aplicarTema(); }};
        findViewById(R.id.temaAmbar).setOnClickListener(temaCl); findViewById(R.id.temaAzul).setOnClickListener(temaCl); findViewById(R.id.temaRojo).setOnClickListener(temaCl); findViewById(R.id.temaVerde).setOnClickListener(temaCl);

        pintarSegCalidad(); pintarSegOrden();
        aplicarPantalla();
        registrarUsbReceiver();
        registrarNetReceiver();

        shuffle = false;   // al abrir: siempre pista siguiente EN ORDEN
        repeat = 0;        // al abrir: siempre sigue con la proxima de la carpeta
        eqEnabled = prefs.getBoolean("eqOn", true);
        pintarShuffle(); pintarRepeat();

        adapter = new SongAdapter();
        list.setAdapter(adapter);
        final EditText etBuscar = (EditText) findViewById(R.id.etBuscar);
        etBuscar.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { programarBusqueda(s.toString()); }
            public void afterTextChanged(android.text.Editable s) {}
        });
        // ===== TECLADO INTERNO: no usar el del radio =====
        etBuscarRef = etBuscar;
        etBuscar.setInputType(android.text.InputType.TYPE_NULL);   // apaga el teclado del sistema
        try { etBuscar.setTextIsSelectable(true); } catch (Exception e) {}
        construirTeclado();
        etBuscar.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ tecladoActivo = etBuscarRef; mostrarTeclado(true); }});
        // NO abrir el teclado por foco (hacia que se abriera solo al entrar a canciones). Solo al TOCAR el campo.
        // Bloquear la accion "Aceptar/Enter" del sistema (era lo que cerraba el radio)
        etBuscar.setOnEditorActionListener(new android.widget.TextView.OnEditorActionListener(){
            public boolean onEditorAction(android.widget.TextView v, int actionId, android.view.KeyEvent e){ return true; }
        });
        etBuscar.setOnKeyListener(new View.OnKeyListener(){
            public boolean onKey(View v, int keyCode, android.view.KeyEvent e){
                if (keyCode == android.view.KeyEvent.KEYCODE_ENTER) return true;   // ignorar Enter
                return false;
            }
        });
        findViewById(R.id.btnLimpiarBuscar).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            etBuscar.setText("");
            mostrarTeclado(false);
            try { android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); imm.hideSoftInputFromWindow(etBuscar.getWindowToken(), 0); } catch (Exception e) {}
        }});
        findViewById(R.id.btnVozBuscar).setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ buscarPorVoz(); }});
        // Si el radio NO tiene reconocimiento de voz (no trae la app de Google), esconder el botón
        try {
            java.util.List<android.content.pm.ResolveInfo> lv = getPackageManager().queryIntentActivities(
                new android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0);
            if (lv == null || lv.isEmpty()) findViewById(R.id.btnVozBuscar).setVisibility(View.GONE);
        } catch (Throwable t) { try { findViewById(R.id.btnVozBuscar).setVisibility(View.GONE); } catch (Exception e) {} }
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int position, long idd) {
                if (modo == 0) { if (tab == 0) abrirCarpeta(position); else if (tab == 1) abrirLista(position); else abrirVideo(position); }
                else if (enBusqueda && carpetaAbierta == carpetaBusqueda) { menuReproBusqueda(position); }
                else { reproducirDeCarpeta(position); }
            }
        });

        // mientras suena la guia, play / siguiente / anterior manejan la guia (como si fuera una cancion)
        btnPlay.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ if (guia != null) { guia.playPausa(); return; } toggle(); }});
        btnNext.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ if (guia != null) { guia.siguientePaso(); return; } siguiente(false); }});
        btnPrev.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ if (guia != null) { guia.pasoAnterior(); return; } anterior(); }});
        btnShuffle.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ ciclarAleatorio(); }});
        btnRepeat.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            repeat = (repeat == 1) ? 0 : 1; pintarRepeat();
        }});
        btnEq.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ mostrarEq(); }});

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar s, int p, boolean fromUser){ if (fromUser && guia != null) { txtCur.setText(fmt(p)); return; } if(fromUser && mp!=null && prepared) txtCur.setText(fmt(p)); }
            public void onStartTrackingTouch(SeekBar s){ arrastrandoSeek = true; }
            public void onStopTrackingTouch(SeekBar s){ arrastrandoSeek = false; if (guia != null) { guia.irA(s.getProgress()); return; } if (modoRadio) { radioCmd("/api/cmd?a=seek&ms=" + s.getProgress()); return; } if(mp!=null && prepared) { mp.seekTo(s.getProgress()); try { if (analizador != null) analizador.saltoA(s.getProgress()); } catch (Exception e) {} } }
        });

        int maxv = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        // Volumen al arrancar: APAGADO por defecto. Aunque se encienda, solo una vez por arranque
        // real y NUNCA si el radio está en mute (así no se cancela el silencio al volver de la cámara).
        if (optVolArranque && !volYaAplicado) {
            volYaAplicado = true;
            if (!estaEnMute()) { am.setStreamVolume(AudioManager.STREAM_MUSIC, (int) (maxv * 0.30), 0); }
        }
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        // Ya NO pedimos prioridad de audio al abrir: eso hacía que el radio quitara el mute
        // al volver de la cámara. Solo se pide cuando el usuario le da play.

        cargarEqGuardado();
        if (esCelular) { try { adaptarCelular(); } catch (Throwable t) {} }
        try { configurarModoApp(); } catch (Throwable t) {}
        escanearMusica();
        // Reintentos por si la memoria USB monta un segundo después de abrir la app (sobre todo la 1ª vez)
        handler.postDelayed(new Runnable(){ public void run(){ if (optAutoDetectar && totalCanciones() == 0) escanearMusica(); } }, 2500);
        handler.postDelayed(new Runnable(){ public void run(){ if (optAutoDetectar && totalCanciones() == 0) escanearMusica(); } }, 6000);

        // PRIMER ARRANQUE tras instalar: dejar todo listo (efectos apagados, auto-detección, detectar USB)
        if (prefs.getBoolean("primeraVez", true)) {
            prefs.edit().putBoolean("primeraVez", false)
                .putInt("efectoModo2", 5)        // efectos de Vista: ecualizador con carátula
                .putBoolean("autoDetectar", true) // detectar USB solo
                .apply();
            efectoModo = 4; optAutoDetectar = true;
            Toast.makeText(this, "Bienvenido. Detectando música del USB…", Toast.LENGTH_LONG).show();
            handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 1200);
            handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 3500);
            handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 8000);
        }
    }

    private int totalCanciones() {
        int n = 0;
        try { for (Carpeta c : carpetas) { if (!c.esLista && c.songs != null) n += c.songs.size(); } } catch (Exception e) {}
        return n;
    }

    private static final int MAX_DEPTH = 9;

    private volatile boolean escaneando = false;
    private volatile boolean rescanPendiente = false;
    private void escanearMusica() {
        if (modoControl) return;                           // control remoto: no tiene musica propia
        if (modoRadio) { rescanAlSalir = true; return; }   // conectado al radio: la lista es la del radio
        if (escaneando) { rescanPendiente = true; return; }  // ya hay uno; no duplicar
        escaneando = true;
        txtCount.setText("Buscando música…");
        new Thread(new Runnable() {
            public void run() {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                try {
                    final ArrayList<Song> found = new ArrayList<Song>();
                    Set<String> vistos = new HashSet<String>();
                    final ArrayList<Song> vidsNuevos = new ArrayList<Song>();
                    videosScan = vidsNuevos; vistosVideoScan = new java.util.HashSet<String>();
                    for (File root : raices()) {
                        buscarAudio(root, found, vistos, 0);
                    }
                    for (Song s : found) { try { prepararBuscable(s); } catch (Throwable e) {} }   // buscador rapido desde el inicio
                    runOnUiThread(new Runnable() {
                        public void run() {
                            if (modoRadio) { rescanAlSalir = true; return; }
                            videos.clear(); videos.addAll(vidsNuevos); vistosVideo.clear();
                            for (Song v : vidsNuevos) vistosVideo.add(v.path);
                            agruparEnCarpetas(found);
                            modo = 0; carpetaAbierta = null;
                            adapter.notifyDataSetChanged();
                            actualizarHeaderLista();
                            calcularPortadasCarpetas();
                            if (optAuto && hayInternet() && !carpetas.isEmpty()) descargarFaltantes();
                            restaurarUltima();
                        }
                    });
                } finally {
                    escaneando = false;
                    if (rescanPendiente) { rescanPendiente = false; handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 500); }
                }
            }
        }).start();
    }

    // Carpeta "Descarga": donde llegan las canciones enviadas por WiFi
    // Carpeta "Videos" dentro del USB (para separar los videos de la música)
    private File carpetaVideos() {
        File d = null;
        try {
            String usb = carpetaVinculada;
            if (usb == null) usb = detectarRutaUsb();
            if (usb != null) { File f = new File(usb, "Videos"); if (!f.exists()) f.mkdirs(); if (f.exists() && f.canWrite()) d = f; }
        } catch (Exception e) {}
        if (d == null) { try { d = new File(Environment.getExternalStorageDirectory(), "Videos"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        if (d == null || !d.exists()) { try { d = new File(getExternalFilesDir(null), "Videos"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        return d;
    }

    private File carpetaArchivos() {
        File d = null;
        try {
            String usb = carpetaVinculada;
            if (usb == null) usb = detectarRutaUsb();
            if (usb != null) { File f = new File(usb, "Archivos"); if (!f.exists()) f.mkdirs(); if (f.exists() && f.canWrite()) d = f; }
        } catch (Exception e) {}
        if (d == null) { try { d = new File(Environment.getExternalStorageDirectory(), "Archivos"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        if (d == null || !d.exists()) { try { d = new File(getExternalFilesDir(null), "Archivos"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        return d;
    }

    private File carpetaDescarga() {
        File d = null;
        // 1) PRIMERO dentro del USB (la memoria enfocada/vinculada), para que se vea en la PC y aparezca en el radio
        try {
            String usb = carpetaVinculada;
            if (usb == null) usb = detectarRutaUsb();
            if (usb != null) { File f = new File(usb, "Descarga"); if (!f.exists()) f.mkdirs(); if (f.exists() && f.canWrite()) d = f; }
        } catch (Exception e) {}
        // 2) Si no hay USB escribible, memoria interna del radio
        if (d == null) { try { d = new File(Environment.getExternalStorageDirectory(), "Descarga"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        if (d == null || !d.exists()) { try { d = new File(getExternalFilesDir(null), "Descarga"); if (!d.exists()) d.mkdirs(); } catch (Exception e) {} }
        return d;
    }

    // Carpetas donde buscar: SIEMPRE incluye "Descarga"; si hay una vinculada, esa; si no, todo
    private ArrayList<File> raices() {
        ArrayList<File> r = new ArrayList<File>();
        // 1) Si hay carpeta vinculada: buscar SOLO ahi (rapido y enfocado)
        if (carpetaVinculada != null) {
            File f = new File(carpetaVinculada);
            if (f.exists() && f.canRead()) { r.add(f); return r; }
        }
        // En el CELULAR no hay USB: se busca en toda la memoria del telefono
        if (esCelular) {
            try { File in = Environment.getExternalStorageDirectory(); if (in != null && in.exists()) r.add(in); } catch (Exception e) {}
            if (!r.isEmpty()) return r;
        }
        // 2) Si no hay vinculada: SOLO unidades USB (nunca la memoria interna, para que sea rapido)
        try {
            for (File u : unidadesDetectadas()) {
                String p = u.getAbsolutePath().toLowerCase(java.util.Locale.US);
                if (p.contains("usb") || p.contains("media_rw") || p.contains("sda") || p.contains("udisk")) r.add(u);
            }
        } catch (Exception e) {}
        if (!r.isEmpty()) return r;
        // 3) Respaldo (si no se detecto USB): carpetas Descarga/Videos
        try { File desc = carpetaDescarga(); if (desc != null && desc.exists() && desc.canRead()) r.add(desc); } catch (Exception e) {}
        try { File vid = carpetaVideos(); if (vid != null && vid.exists() && vid.canRead()) r.add(vid); } catch (Exception e) {}
        if (r.isEmpty()) r.addAll(raicesBase());
        return r;
    }
    // Cuenta rápida de canciones en una carpeta (poca profundidad) para saber si tiene música
    private int contarMusicaRapido(File dir, int depth) {
        if (dir == null || depth > 4) return 0;
        File[] hijos; try { hijos = dir.listFiles(); } catch (Exception e) { return 0; }
        if (hijos == null) return 0;
        int n = 0;
        for (File f : hijos) {
            try {
                if (f.isDirectory()) {
                    String nm = f.getName();
                    if (nm.startsWith(".") || nm.equalsIgnoreCase("Android")) continue;
                    n += contarMusicaRapido(f, depth + 1);
                } else {
                    String low = f.getName().toLowerCase(Locale.US);
                    if (low.endsWith(".mp3") || low.endsWith(".m4a") || low.endsWith(".aac") || low.endsWith(".flac") || low.endsWith(".wav") || low.endsWith(".ogg")) n++;
                }
                if (n > 300) return n;  // suficiente para saber que tiene música
            } catch (Exception e) {}
        }
        return n;
    }
    // Busca la MEMORIA USB (externa, no la interna) que tenga música. Devuelve su ruta o null.
    private String detectarRutaUsb() {
        String interno = "";
        try { interno = Environment.getExternalStorageDirectory().getCanonicalPath(); } catch (Exception e) { try { interno = Environment.getExternalStorageDirectory().getAbsolutePath(); } catch (Exception e2) {} }
        java.util.LinkedHashSet<String> cand = new java.util.LinkedHashSet<String>();
        try { String sec = System.getenv("SECONDARY_STORAGE"); if (sec != null) for (String p : sec.split(":")) cand.add(p); } catch (Exception e) {}
        for (String raiz : new String[]{ "/storage", "/mnt", "/mnt/media_rw" }) {
            File r = new File(raiz);
            File[] hs = null; try { hs = r.listFiles(); } catch (Exception e) {}
            if (hs != null) for (File h : hs) { try { if (h.isDirectory() && h.canRead()) cand.add(h.getAbsolutePath()); } catch (Exception e) {} }
        }
        String mejor = null; int mejorN = 0;
        for (String p : cand) {
            try {
                File f = new File(p);
                if (!f.isDirectory() || !f.canRead()) continue;
                String cp; try { cp = f.getCanonicalPath(); } catch (Exception e) { cp = f.getAbsolutePath(); }
                String low = cp.toLowerCase(Locale.US);
                if (cp.equals(interno)) continue;
                if (low.endsWith("/emulated") || low.endsWith("/self") || low.equals("/storage") || low.equals("/mnt") || low.contains("emulated/0")) continue;
                int n = contarMusicaRapido(f, 0);
                if (n > mejorN) { mejorN = n; mejor = cp; }
            } catch (Exception e) {}
        }
        return mejorN > 0 ? mejor : null;
    }
    // Detecta el USB y enfoca SOLO en él (ignora la memoria interna del radio)
    private void detectarYEnfocarUsb() {
        final TextView t = (TextView) findViewById(R.id.txtDetectUsb);
        if (t != null) t.setText("Buscando la memoria USB…");
        new Thread(new Runnable() {
            public void run() {
                String usbTmp = null;
                try { usbTmp = detectarRutaUsb(); } catch (Throwable e) {}
                final String usb = usbTmp;
                runOnUiThread(new Runnable() {
                    public void run() {
                        try {
                            if (usb != null) {
                                carpetaVinculada = usb;
                                try { prefs.edit().putString("carpetaVinc", usb).apply(); } catch (Exception e) {}
                                if (t != null) t.setText("Enfocado en el USB. Cargando…");
                                try { escanearMusica(); } catch (Throwable e) {}
                                handler.postDelayed(new Runnable(){ public void run(){
                                    try {
                                        if (t != null) t.setText("USB: " + totalCanciones() + " canciones (solo memoria USB)");
                                        pintarAjustes();
                                    } catch (Throwable e) {}
                                }}, 1200);
                            } else {
                                if (t != null) t.setText("No se encontró memoria USB con música. Revisa que esté conectada.");
                                try { escanearMusica(); } catch (Throwable e) {}
                            }
                        } catch (Throwable e) {
                            if (t != null) t.setText("No se pudo detectar. Intenta de nuevo.");
                        }
                    }
                });
            }
        }).start();
    }

    private final Runnable cierreTecladoPendiente = new Runnable(){ public void run(){ try { mostrarTeclado(false); } catch (Exception e) {} } };
    private void programarBusqueda(String q) {
        busquedaTexto = q;
        try { handler.removeCallbacks(busquedaPendiente); } catch (Exception e) {}
        try { handler.removeCallbacks(cierreTecladoPendiente); } catch (Exception e) {}
        handler.postDelayed(busquedaPendiente, 450);        // filtra 0.45s tras la ultima tecla (el teclado NO se cierra solo: molestaba al escribir)
    }
    // ===== TECLADO INTERNO (no depende del teclado del radio) =====
    private void construirTeclado() {
        tecladoPanel = findViewById(R.id.tecladoPanel);
        if (tecladoPanel == null) return;
        armarTeclasEn((android.widget.LinearLayout) tecladoPanel, false);
    }
    // Arma las teclas dentro de un contenedor. esPopup=true -> boton "Listo" (cierra flotante); false -> "Buscar" (filtra+cierra panel)
    private boolean tecladoNumeros = false;
    private android.widget.LinearLayout tecladoContActual = null;
    private boolean tecladoEsPopupActual = false;
    private void armarTeclasEn(android.widget.LinearLayout cont, final boolean esPopup) {
        tecladoContActual = cont; tecladoEsPopupActual = esPopup;
        cont.removeAllViews();
        tecladoPreview = null;
        final float d = getResources().getDisplayMetrics().density;
        int hFila = (int)(48 * d);
        // Barra con lo que se escribe ARRIBA del teclado (solo flotante: ahi el teclado tapa el campo)
        if (esPopup) {
            android.widget.TextView prev = new android.widget.TextView(this);
            prev.setSingleLine(true); prev.setTextSize(20);
            prev.setBackgroundColor(0xFF000000);
            int pp=(int)(10*d); prev.setPadding(pp,pp,pp,pp);
            String ini = (tecladoActivo!=null && tecladoActivo.getText()!=null)? tecladoActivo.getText().toString() : "";
            if (ini.length()>0) { prev.setText(ini); prev.setTextColor(0xFFFFFFFF); }
            else { prev.setText("Escribe aquí..."); prev.setTextColor(0xFF888899); }
            android.widget.LinearLayout.LayoutParams plp = new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            plp.setMargins(0,0,0,(int)(6*d)); prev.setLayoutParams(plp);
            cont.addView(prev);
            tecladoPreview = prev;
        }
        // SOLO letras (o numeros/simbolos si tecladoNumeros). Numeros ocultos tras el boton 123.
        String[] filas;
        if (tecladoNumeros) filas = new String[]{ "1234567890", "-/:()$&@#", ".,?!+%_\"" };
        else filas = new String[]{ "QWERTYUIOP", "ASDFGHJKLÑ", "ZXCVBNM" };
        for (int r = 0; r < filas.length; r++) {
            android.widget.LinearLayout fila = new android.widget.LinearLayout(this);
            fila.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            fila.setLayoutParams(new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, hFila));
            String f2 = filas[r];
            for (int i = 0; i < f2.length(); i++) {
                final String ch = String.valueOf(f2.charAt(i));
                fila.addView(crearTecla(ch, 1f, new Runnable(){ public void run(){ escribirTecla(ch); }}));
            }
            cont.addView(fila);
        }
        // fila de acciones
        android.widget.LinearLayout fila = new android.widget.LinearLayout(this);
        fila.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        fila.setLayoutParams(new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, hFila));
        if (tecladoNumeros) {
            fila.addView(crearTeclaAccion("ABC", 2f, new Runnable(){ public void run(){ tecladoNumeros = false; armarTeclasEn(tecladoContActual, tecladoEsPopupActual); }}));
            fila.addView(crearTeclaAccion("Espacio", 4.5f, new Runnable(){ public void run(){ escribirTecla(" "); }}));
            fila.addView(crearTeclaAccion("⌫ Borrar", 2.2f, new Runnable(){ public void run(){ borrarTecla(); }}));
        } else {
            // el boton 123 va donde iba Mayus (Mayus se quita: la busqueda no distingue mayus/minus)
            fila.addView(crearTeclaAccion("123", 1.8f, new Runnable(){ public void run(){ tecladoNumeros = true; armarTeclasEn(tecladoContActual, tecladoEsPopupActual); }}));
            fila.addView(crearTeclaAccion("Espacio", 4.6f, new Runnable(){ public void run(){ escribirTecla(" "); }}));
            fila.addView(crearTeclaAccion("⌫ Borrar", 2.2f, new Runnable(){ public void run(){ borrarTecla(); }}));
        }
        if (esPopup) {
            android.widget.Button b = crearTeclaAccion("✓ Listo", 2.4f, new Runnable(){ public void run(){ cerrarTecladoPopup(); }});
            b.setTextColor(0xFF1A1A1A);
            android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
            gd.setColor(accent); gd.setCornerRadius(9 * d);
            b.setBackgroundDrawable(gd);
            fila.addView(b);
        } else {
            fila.addView(crearTeclaBuscar());
        }
        cont.addView(fila);
    }
    private android.widget.Button crearTeclaBuscar() {
        android.widget.Button b = new android.widget.Button(this);
        b.setText("Buscar");
        b.setAllCaps(false);
        b.setTextColor(0xFF1A1A1A);
        b.setTextSize(16);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setTextSize(16);
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(accent); gd.setCornerRadius(9 * getResources().getDisplayMetrics().density);
        b.setBackgroundDrawable(gd);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 3f);
        lp.setMargins(4, 4, 4, 4);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            // filtrar YA (sin esperar) y esconder el teclado para ver la lista filtrada
            try { handler.removeCallbacks(busquedaPendiente); } catch (Exception e) {}
            try { filtrarBusqueda(etBuscarRef != null ? etBuscarRef.getText().toString() : ""); } catch (Exception e) {}
            mostrarTeclado(false);
        }});
        return b;
    }
    private android.widget.Button crearTecla(String texto, float peso, final Runnable accion) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(texto);
        b.setAllCaps(false);
        b.setTextColor(0xFFF4F4F8);
        b.setTextSize(16);
        b.setBackgroundResource(R.drawable.tecla);
        b.setTextSize(18);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.MATCH_PARENT, peso);
        lp.setMargins(4, 4, 4, 4);
        b.setLayoutParams(lp);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ accion.run(); } });
        return b;
    }
    private android.widget.Button crearTeclaAccion(String texto, float peso, final Runnable accion) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(texto);
        b.setAllCaps(false);
        b.setTextColor(0xFFCFCFDA);
        b.setTextSize(15);
        b.setBackgroundResource(R.drawable.tecla_accion);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.MATCH_PARENT, peso);
        lp.setMargins(4, 4, 4, 4);
        b.setLayoutParams(lp);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ accion.run(); } });
        return b;
    }
    private void escribirTecla(String ch) {
        EditText et = (tecladoActivo != null) ? tecladoActivo : etBuscarRef;
        if (et == null) return;
        String c = ch.toLowerCase(java.util.Locale.US);   // siempre minuscula (la busqueda no distingue mayus/minus)
        if (ch.equals(" ")) c = " ";
        int pos = et.getSelectionStart(); if (pos < 0) pos = et.getText().length();
        try { et.getText().insert(pos, c); } catch (Exception e) { et.append(c); }
        actualizarPreviewTeclado(et);
    }
    private void borrarTecla() {
        EditText et = (tecladoActivo != null) ? tecladoActivo : etBuscarRef;
        if (et == null) return;
        int pos = et.getSelectionStart();
        if (pos > 0) { try { et.getText().delete(pos - 1, pos); } catch (Exception e) {} }
        else { int L = et.getText().length(); if (L>0) et.getText().delete(L-1, L); }
        actualizarPreviewTeclado(et);
    }
    private void actualizarPreviewTeclado(EditText et) {
        if (tecladoPreview == null || et == null) return;
        String s = (et.getText()!=null)? et.getText().toString() : "";
        if (s.length()>0) { tecladoPreview.setText(s); tecladoPreview.setTextColor(0xFFFFFFFF); }
        else { tecladoPreview.setText("Escribe aquí..."); tecladoPreview.setTextColor(0xFF888899); }
    }
    // Teclado FLOTANTE para cualquier campo (dialogos: buscar caratula, renombrar, etc.)
    private void tecladoEnCampo(final EditText et) {
        if (et == null) return;
        et.setInputType(android.text.InputType.TYPE_NULL);
        try { et.setTextIsSelectable(true); } catch (Exception e) {}
        et.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ abrirTecladoPopup(et); }});
        et.setOnFocusChangeListener(new View.OnFocusChangeListener(){ public void onFocusChange(View v, boolean f){ if (f) abrirTecladoPopup(et); }});
    }
    private void abrirTecladoPopup(final EditText et) {
        tecladoActivo = et;
        tecladoNumeros = false;
        try { android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); imm.hideSoftInputFromWindow(et.getWindowToken(), 0); } catch (Exception e) {}
        android.widget.LinearLayout cont = new android.widget.LinearLayout(this);
        cont.setOrientation(android.widget.LinearLayout.VERTICAL);
        cont.setBackgroundColor(0xF2101018);
        int pad = (int)(8 * getResources().getDisplayMetrics().density);
        cont.setPadding(pad, pad, pad, pad);
        armarTeclasEn(cont, true);
        int alto = (int)(272 * getResources().getDisplayMetrics().density);
        tecladoPop = new android.widget.PopupWindow(cont, android.view.ViewGroup.LayoutParams.MATCH_PARENT, alto);
        tecladoPop.setFocusable(false);          // NO robar el foco al dialogo (el cursor sigue en el campo)
        tecladoPop.setOutsideTouchable(false);
        try { tecladoPop.showAtLocation(et.getRootView(), android.view.Gravity.BOTTOM, 0, 0); } catch (Exception e) {}
    }
    private void cerrarTecladoPopup() {
        tecladoPreview = null;
        try { if (tecladoPop != null) { tecladoPop.dismiss(); tecladoPop = null; } } catch (Exception e) {}
    }
    private void mostrarTeclado(boolean ver) {
        if (ver) { tecladoNumeros = false; try { construirTeclado(); } catch (Exception e) {} }
        if (tecladoPanel == null) return;
        // esconder SIEMPRE el teclado del sistema
        try { android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); if (etBuscarRef != null) imm.hideSoftInputFromWindow(etBuscarRef.getWindowToken(), 0); } catch (Exception e) {}
        tecladoPanel.setVisibility(ver ? View.VISIBLE : View.GONE);
    }
    private void abrirExplorador() {
        expEnRaices = true;
        expActual = null;
        pintarExplorador();
        mostrarPane(3);
    }
    private ArrayList<File> unidadesDetectadas() {
        LinkedHashSet<String> paths = new LinkedHashSet<String>();
        try { paths.add(Environment.getExternalStorageDirectory().getAbsolutePath()); } catch (Exception e) {}
        try { String sec = System.getenv("SECONDARY_STORAGE"); if (sec != null) for (String p : sec.split(":")) paths.add(p); } catch (Exception e) {}
        try { String ext = System.getenv("EXTERNAL_STORAGE"); if (ext != null) paths.add(ext); } catch (Exception e) {}
        String[] contenedores = { "/storage", "/mnt", "/mnt/media_rw", "/mnt/usb", "/mnt/usbhost", "/mnt/runtime/default" };
        for (String cp : contenedores) {
            try {
                File cf = new File(cp);
                if (cf.exists() && cf.isDirectory()) {
                    File[] subs = cf.listFiles();
                    if (subs != null) for (File s : subs) {
                        try {
                            String nn = s.getName().toLowerCase(java.util.Locale.US);
                            if (s.isDirectory() && s.canRead() && !nn.equals("self") && !nn.equals("emulated") && !nn.startsWith(".")) paths.add(s.getAbsolutePath());
                        } catch (Exception e) {}
                    }
                }
            } catch (Exception e) {}
        }
        String[] comunes = { "/mnt/usb_storage", "/mnt/sdcard/usbStorage", "/udisk", "/mnt/udisk", "/mnt/sda1", "/mnt/ext_sdcard" };
        for (String p : comunes) paths.add(p);
        ArrayList<File> r = new ArrayList<File>();
        for (String p : paths) {
            try { File fi = new File(p); if (fi.exists() && fi.isDirectory() && fi.canRead()) r.add(fi); } catch (Exception e) {}
        }
        return r;
    }
    private String etiquetaUnidad(File f) {
        String p = f.getAbsolutePath().toLowerCase(java.util.Locale.US);
        String nombre = f.getName();
        String interno = "";
        try { interno = Environment.getExternalStorageDirectory().getAbsolutePath().toLowerCase(java.util.Locale.US); } catch (Exception e) {}
        if (p.contains("emulated") || p.equals(interno)) return "[MEMORIA INTERNA]  " + f.getAbsolutePath();
        if (p.contains("usb") || p.contains("media_rw") || p.contains("sda") || p.contains("udisk")) return "[USB]  " + nombre + "   (" + f.getAbsolutePath() + ")";
        return "[UNIDAD]  " + nombre + "   (" + f.getAbsolutePath() + ")";
    }
    private ArrayList<File> raicesBase() {
        LinkedHashSet<String> paths = new LinkedHashSet<String>();
        try { paths.add(Environment.getExternalStorageDirectory().getAbsolutePath()); } catch (Exception e) {}
        try { String sec = System.getenv("SECONDARY_STORAGE"); if (sec != null) for (String p : sec.split(":")) paths.add(p); } catch (Exception e) {}
        try { String ext = System.getenv("EXTERNAL_STORAGE"); if (ext != null) paths.add(ext); } catch (Exception e) {}
        String[] comunes = {
            "/storage", "/mnt", "/mnt/usb", "/mnt/usbhost", "/mnt/usbhost1", "/mnt/usbhost0",
            "/mnt/usb_storage", "/mnt/usb1", "/mnt/sdcard/usbStorage", "/mnt/media_rw",
            "/storage/usb", "/storage/usbdisk", "/storage/UsbDriveA", "/storage/usbotg",
            "/udisk", "/mnt/udisk", "/mnt/sda", "/mnt/sda1", "/mnt/ext_sdcard"
        };
        for (String p : comunes) paths.add(p);
        ArrayList<File> r = new ArrayList<File>();
        for (String p : paths) {
            try { File f = new File(p); if (f.exists() && f.canRead()) r.add(f); } catch (Exception e) {}
        }
        return r;
    }

    private ArrayList<Song> videosScan = new ArrayList<Song>();
    private java.util.HashSet<String> vistosVideoScan = new java.util.HashSet<String>();
    private void buscarAudio(File dir, ArrayList<Song> out, Set<String> vistos, int depth) {
        if (dir == null || depth > MAX_DEPTH || out.size() > 5000) return;
        File[] hijos;
        try { hijos = dir.listFiles(); } catch (Exception e) { return; }
        if (hijos == null) return;
        for (File f : hijos) {
            try {
                if (f.isDirectory()) {
                    String nm = f.getName();
                    if (nm.startsWith(".") || nm.equalsIgnoreCase("Android")) continue;
                    buscarAudio(f, out, vistos, depth + 1);
                } else {
                    String low = f.getName().toLowerCase(Locale.US);
                    if (low.endsWith(".mp3") || low.endsWith(".m4a") || low.endsWith(".aac")
                        || low.endsWith(".wav") || low.endsWith(".ogg") || low.endsWith(".flac")
                        || low.endsWith(".wma") || low.endsWith(".opus")) {
                        String path = f.getAbsolutePath();
                        if (vistos.contains(path)) continue;
                        vistos.add(path);
                        Song s = new Song();
                        s.path = path;
                        s.title = limpiarNombre(f.getName());
                        s.artist = "";
                        s.dur = 0;
                        s.albumId = 0;
                        try { s.fecha = f.lastModified(); } catch (Exception ex) { s.fecha = 0; }
                        out.add(s);
                    } else if (low.endsWith(".mp4") || low.endsWith(".3gp") || low.endsWith(".m4v")
                        || low.endsWith(".mkv") || low.endsWith(".webm") || low.endsWith(".avi") || low.endsWith(".mov")) {
                        String path = f.getAbsolutePath();
                        if (vistosVideoScan.contains(path)) continue;
                        vistosVideoScan.add(path);
                        Song v = new Song();
                        v.path = path;
                        v.title = limpiarNombre(f.getName());
                        try { v.fecha = f.lastModified(); } catch (Exception ex) { v.fecha = 0; }
                        videosScan.add(v);
                    }
                }
            } catch (Exception e) {}
        }
    }

    private String limpiarNombre(String n) {
        if (n == null) return "(sin nombre)";
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        return n.replace('_', ' ').trim();
    }

    // Nombre a mostrar de una canción: usa el título, y si no hay, saca el nombre del archivo desde el path.
    private String nombreDe(Song s) {
        if (s == null) return "";
        if (s.title != null && s.title.trim().length() > 0) return s.title;
        if (s.path != null) { try { return limpiarNombre(new File(s.path).getName()); } catch (Exception e) {} }
        return "";
    }

    // Lee título/artista/carátula reales del archivo que suena (trabajo pesado en 2º plano = no traba)
    private void cargarMetadatosActual(final Song s) {
        if (s == null) return;
        rutaActualCache = s.path;
        if (eqNombre != null) eqNombre.setInfo(s.artist != null && s.artist.length() > 0 ? s.artist : "", s.title);
        final int animDirCap = animDir; animDir = 0;
        // RÁPIDO (hilo principal): mostrar lo que ya sabemos y animar
        txtTitle.setText(s.title);
        txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
        animarEntradaCaratula(animDirCap);
        final String pathCap = s.path;
        // PESADO (2º plano): leer metadatos del archivo + decodificar carátula + desenfoque
        new Thread(new Runnable() {
            public void run() {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                final String[] m = new String[3];
                Bitmap bmp = null;
                try {
                    MediaMetadataRetriever r = new MediaMetadataRetriever();
                    r.setDataSource(pathCap);
                    m[0] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                    m[1] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                    m[2] = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                    byte[] pic = r.getEmbeddedPicture();
                    try { r.release(); } catch (Exception e) {}
                    if (pic != null) bmp = decodeEscalado(pic, 512);
                } catch (Exception e) {}
                if (bmp == null) {
                    byte[] c = null;
                    synchronized (artCache) { if (artCache.containsKey(pathCap)) c = artCache.get(pathCap); }
                    if (c != null) { try { bmp = decodeEscalado(c, 512); } catch (Exception e) {} }
                }
                final Bitmap portada = bmp;
                final Bitmap fondo = (bmp != null) ? desenfocar(bmp, 60, 7) : null;
                runOnUiThread(new Runnable() {
                    public void run() {
                        // Si el usuario ya cambió de canción, no aplicar (evita parpadeo y pintar la carátula equivocada)
                        if (pathCap == null || !pathCap.equals(rutaActualCache)) return;
                        if (m[0] != null && m[0].trim().length() > 0) { s.title = m[0]; txtTitle.setText(m[0]); }
                        if (m[1] != null && m[1].trim().length() > 0) { s.artist = m[1]; txtArtist.setText(m[1]); }
                        if (m[2] != null && m[2].trim().length() > 0) s.album = m[2];
                        s.buscable = null;
                        if (eqNombre != null) eqNombre.setInfo(s.artist != null && s.artist.length() > 0 ? s.artist : "", s.title);
                        portadaActualBmp = portada;
                        if (discoView != null) discoView.setCover(portada);   // portada al centro del disco (null = disco genérico)
                        // si estamos en modo Disco, rearmar el disco con la caratula NITIDA recien cargada (evita centro opaco/viejo)
                        if (efectoModo == 6 && discoImg != null) {
                            discoBmpCache = null; discoCacheKey = null;
                            rearmarDisco();
                        }
                        if (portada != null) {
                            imgArt.setImageBitmap(portada);
                            if (txtNombreGrande != null) txtNombreGrande.setVisibility(View.GONE);
                            try {
                                Bitmap fbg = (fondo != null) ? fondo : Bitmap.createScaledBitmap(portada, 20, 20, true);
                                imgArtBg.setImageBitmap(fbg);
                                imgArtBg.setBackgroundColor(0xFF06060A);
                                android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix(); cm.setSaturation(1.5f);
                                android.graphics.ColorMatrix osc = new android.graphics.ColorMatrix(); osc.setScale(0.72f, 0.72f, 0.72f, 1f);
                                cm.postConcat(osc);
                                imgArtBg.setColorFilter(new android.graphics.ColorMatrixColorFilter(cm));
                            } catch (Exception e) { imgArtBg.setImageDrawable(null); imgArtBg.setBackgroundColor(0xFF06060A); }
                            artScrim.setVisibility(View.VISIBLE);
                        } else {
                            imgArt.setImageDrawable(new ColorDrawable(0x00000000));
                            imgArtBg.setImageDrawable(null); imgArtBg.setColorFilter(null); imgArtBg.setBackgroundColor(0xFF000000);
                            artScrim.setVisibility(View.GONE);
                            if (txtNombreGrande != null) { txtNombreGrande.setText(nombreDe(s)); txtNombreGrande.setVisibility(View.VISIBLE); }
                        }
                        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                    }
                });
            }
        }).start();
    }
    // Animación de entrada de la carátula (deslizar + giro 3D)
    private void animarEntradaCaratula(int animDirLocal) {
        if (animDirLocal == 0) return;
        try {
            int w = imgArt.getWidth(); if (w <= 0) w = 400;
            android.view.animation.AnimationSet set = new android.view.animation.AnimationSet(true);
            android.view.animation.TranslateAnimation ta = new android.view.animation.TranslateAnimation(animDirLocal * w * 0.6f, 0, 0, 0);
            android.view.animation.ScaleAnimation sa = new android.view.animation.ScaleAnimation(
                0.3f, 1f, 0.85f, 1f,
                android.view.animation.Animation.RELATIVE_TO_SELF, animDirLocal == 1 ? 0f : 1f,
                android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f);
            android.view.animation.AlphaAnimation aa = new android.view.animation.AlphaAnimation(0.2f, 1f);
            set.addAnimation(ta); set.addAnimation(sa); set.addAnimation(aa);
            set.setDuration(340);
            set.setInterpolator(new android.view.animation.DecelerateInterpolator());
            imgArt.startAnimation(set);
            if (imgArtBg != null) { android.view.animation.AlphaAnimation ab = new android.view.animation.AlphaAnimation(0.4f, 1f); ab.setDuration(340); imgArtBg.startAnimation(ab); }
        } catch (Exception e) {}
    }

    private void construirOrden() {
        order.clear();
        for (int i = 0; i < songs.size(); i++) order.add(i);
        if (shuffle) Collections.shuffle(order);
    }

    // Agrupa las canciones encontradas por carpeta
    private void agruparEnCarpetas(ArrayList<Song> found) {
        carpetas.clear();
        LinkedHashMap<String, Carpeta> map = new LinkedHashMap<String, Carpeta>();
        for (Song s : found) {
            String dir;
            try { dir = new File(s.path).getParent(); } catch (Exception e) { dir = "/"; }
            if (dir == null) dir = "/";
            Carpeta c = map.get(dir);
            if (c == null) {
                c = new Carpeta();
                c.path = dir;
                String nm = new File(dir).getName();
                c.name = (nm == null || nm.length() == 0) ? dir : nm;
                map.put(dir, c);
            }
            c.songs.add(s);
        }
        carpetas.addAll(map.values());
        for (Carpeta c : carpetas) ordenarSongs(c.songs);
        Collections.sort(carpetas, new Comparator<Carpeta>() {
            public int compare(Carpeta a, Carpeta b) { return a.name.compareToIgnoreCase(b.name); }
        });
    }

    private void actualizarHeaderLista() {
        Button br = (Button) findViewById(R.id.btnReproCarpeta);
        Button ba = (Button) findViewById(R.id.btnAleatCarpeta);
        View tabsRow = findViewById(R.id.tabsRow);
        if (modo == 0) {
            btnVolver.setText("\u2039 Menú principal");
            if (tab == 0) txtCount.setText(carpetas.isEmpty() ? "No se encontró música (revisa el USB)" : (carpetas.size() + " carpetas"));
            else txtCount.setText(nombresListas.size() + " listas");
            if (modoRadio) txtCount.setText("RADIO · " + txtCount.getText());
            br.setVisibility(View.GONE); ba.setVisibility(View.GONE);
            tabsRow.setVisibility(View.VISIBLE);
        } else {
            btnVolver.setText(carpetaAbierta != null && carpetaAbierta.esLista ? "\u2039 Atrás (Listas)" : "\u2039 Atrás (Carpetas)");
            txtCount.setText((carpetaAbierta != null ? carpetaAbierta.name : "") + " · " + cancionesCarpeta.size() + " canciones");
            br.setVisibility(View.VISIBLE); ba.setVisibility(View.VISIBLE);
            tabsRow.setVisibility(View.GONE);
        }
    }

    private void setTab(int t) {
        tab = t; modo = 0; carpetaAbierta = null;
        ((Button) findViewById(R.id.tabCarpetas)).setTextColor(t == 0 ? accent : 0xFF8B8B9A);
        findViewById(R.id.tabCarpetas).setBackgroundColor(t == 0 ? 0xFF262633 : 0xFF1C1C26);
        ((Button) findViewById(R.id.tabListas)).setTextColor(t == 1 ? accent : 0xFF8B8B9A);
        findViewById(R.id.tabListas).setBackgroundColor(t == 1 ? 0xFF262633 : 0xFF1C1C26);
        Button tv = (Button) findViewById(R.id.tabVideos);
        if (tv != null) { tv.setTextColor(t == 2 ? accent : 0xFF8B8B9A); tv.setBackgroundColor(t == 2 ? 0xFF262633 : 0xFF1C1C26); }
        if (t == 0) { calcularPortadasCarpetas(); }
        if (t == 1) { construirNombresListas(); calcularPortadasListas(); }
        adapter.notifyDataSetChanged();
        list.setSelection(0);
        actualizarHeaderLista();
    }

    private void construirNombresListas() {
        nombresListas.clear();
        if (modoRadio) { nombresListas.addAll(listasRadioNombres); return; }
        nombresListas.add("Favoritas");
        // Primero, el orden que el usuario haya guardado
        try {
            String s = prefs.getString("ordenListas", "");
            if (s.length() > 0) {
                org.json.JSONArray a = new org.json.JSONArray(s);
                for (int i = 0; i < a.length(); i++) { String k = a.optString(i); if (!k.equals("Favoritas") && listas.has(k) && !nombresListas.contains(k)) nombresListas.add(k); }
            }
        } catch (Exception e) {}
        // Luego, cualquier lista nueva que aún no esté en el orden
        java.util.Iterator<String> it = listas.keys();
        while (it.hasNext()) { String k = it.next(); if (!k.equals("Favoritas") && !nombresListas.contains(k)) nombresListas.add(k); }
    }
    private Song songPorRuta(String path) {
        for (Carpeta c : carpetas) for (Song s : c.songs) if (s.path.equals(path)) return s;
        return null;
    }
    // Restaura la última canción que sonaba (y su posición), lista para dar Play. Solo una vez al abrir.
    private void restaurarUltima() {
        if (yaRestaurado || !optResume) return;
        String lp = prefs.getString("lastPath", null);
        if (lp == null) return;
        Song s = songPorRuta(lp);
        if (s == null) return;   // el USB aún no está listo; se reintenta en el próximo escaneo
        for (Carpeta c : carpetas) {
            int ix = c.songs.indexOf(s);
            if (ix >= 0) {
                songs.clear(); songs.addAll(c.songs); construirOrden();
                posEnOrden = order.indexOf(ix); if (posEnOrden < 0) posEnOrden = 0;
                noAutoStart = !optAutoplay;              // cargar en pausa (lista para Play), salvo que auto-reproducir esté activo
                posGuardadaMs = prefs.getInt("lastPos", 0);
                yaRestaurado = true;
                cargarYReproducir();
                break;
            }
        }
    }
    private void abrirLista(int pos) {
        if (pos < 0 || pos >= nombresListas.size()) return;
        if (modoRadio) { abrirListaRadio(nombresListas.get(pos)); return; }
        String n = nombresListas.get(pos);
        ArrayList<Song> arr = new ArrayList<Song>();
        try { org.json.JSONArray a = listas.getJSONArray(n); for (int k = 0; k < a.length(); k++) { Song s = songPorRuta(a.optString(k)); if (s != null) arr.add(s); } } catch (Exception e) {}
        carpetaAbierta = new Carpeta(); carpetaAbierta.name = n; carpetaAbierta.esLista = true; carpetaAbierta.songs = arr;
        cancionesCarpeta = arr; modo = 1;
        adapter.notifyDataSetChanged(); list.setSelection(0); actualizarHeaderLista();
    }

    private Song cancionActual() {
        if (posEnOrden >= 0 && posEnOrden < order.size() && order.get(posEnOrden) < songs.size()) return songs.get(order.get(posEnOrden));
        return null;
    }
    private int indiceEnArray(org.json.JSONArray a, String v) { for (int i = 0; i < a.length(); i++) { if (v.equals(a.optString(i))) return i; } return -1; }
    private org.json.JSONArray sinIndice(org.json.JSONArray a, int idx) { org.json.JSONArray n = new org.json.JSONArray(); for (int i = 0; i < a.length(); i++) { if (i != idx) n.put(a.optString(i)); } return n; }
    private void guardarListas() { prefs.edit().putString("listas", listas.toString()).apply(); }
    private boolean enAlgunaLista(String path) {
        java.util.Iterator<String> it = listas.keys();
        while (it.hasNext()) { try { if (indiceEnArray(listas.getJSONArray(it.next()), path) >= 0) return true; } catch (Exception e) {} }
        return false;
    }
    private void pintarFav() {
        Button b = (Button) findViewById(R.id.btnFav); Song s = cancionActual(); boolean fav = false;
        if (s != null) fav = enAlgunaLista(s.path);
        b.setTextColor(fav ? accent : 0xFFFFFFFF);
    }
    private void toggleFav() {
        if (modoRadio) { radioCmd("/api/lista_agregar?n=Favoritas&actual=1"); Toast.makeText(this, "Agregada a Favoritas del radio", Toast.LENGTH_SHORT).show(); return; }
        Song s = cancionActual(); if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        try { org.json.JSONArray f = listas.getJSONArray("Favoritas"); int idx = indiceEnArray(f, s.path);
            if (idx >= 0) listas.put("Favoritas", sinIndice(f, idx)); else f.put(s.path);
            guardarListas(); pintarFav(); } catch (Exception e) {}
    }
    private void agregarALista(final String n, final Song s) {
        try {
            if (!listas.has(n)) listas.put(n, new org.json.JSONArray());
            final org.json.JSONArray a = listas.getJSONArray(n);
            if (indiceEnArray(a, s.path) >= 0) {
                new AlertDialog.Builder(this).setMessage("Ya está en \"" + n + "\". ¿Agregar otra vez?")
                    .setPositiveButton("Sí", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) { a.put(s.path); guardarListas(); Toast.makeText(MainActivity.this, "Agregada a " + n, Toast.LENGTH_SHORT).show(); pintarFav(); }
                    }).setNegativeButton("No", null).show();
                return;
            }
            a.put(s.path); guardarListas();
            Toast.makeText(this, "Agregada a " + n, Toast.LENGTH_SHORT).show(); pintarFav();
        } catch (Exception e) {}
    }
    private void mostrarMasLista() {
        if (modoRadio) { masListaRadio(); return; }
        final Song s = cancionActual(); if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        construirNombresListas();
        final ArrayList<String> opts = new ArrayList<String>(nombresListas); opts.add("+ Crear nueva lista");
        AlertDialog.Builder b = new AlertDialog.Builder(this); b.setTitle("Agregar a lista");
        b.setItems(opts.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) {
                if (w == opts.size() - 1) crearListaDialog(s); else agregarALista(opts.get(w), s);
            }
        });
        b.show();
    }
    private void crearListaDialog(final Song s) {
        final EditText et = new EditText(this); et.setHint("Nombre de la lista"); tecladoEnCampo(et);
        AlertDialog.Builder b = new AlertDialog.Builder(this); b.setTitle("Nueva lista"); b.setView(et);
        b.setPositiveButton("Crear", new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) { String n = et.getText().toString().trim(); if (n.length() > 0) agregarALista(n, s); }
        });
        b.setNegativeButton("Cancelar", null); b.show();
    }
    private void quitarDeListaActual(final int p) {
        if (p < 0 || p >= cancionesCarpeta.size()) return;
        final Song s = cancionesCarpeta.get(p);
        new AlertDialog.Builder(this).setMessage("¿Quitar de la lista \"" + carpetaAbierta.name + "\"?")
            .setPositiveButton("Quitar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    try { org.json.JSONArray a = listas.getJSONArray(carpetaAbierta.name); int idx = indiceEnArray(a, s.path); if (idx >= 0) { listas.put(carpetaAbierta.name, sinIndice(a, idx)); guardarListas(); } } catch (Exception e) {}
                    cancionesCarpeta.remove(p); adapter.notifyDataSetChanged(); actualizarHeaderLista();
                }
            }).setNegativeButton("Cancelar", null).show();
    }

    // Eliminar una canción del USB (borrado real del archivo)
    private void borrarCancion(final int p) {
        if (p < 0 || p >= cancionesCarpeta.size()) return;
        final Song s = cancionesCarpeta.get(p);
        String nom = nombreDe(s);
        new AlertDialog.Builder(this)
            .setTitle("Eliminar canción")
            .setMessage("¿Borrar este archivo del USB?\n\n" + nom + "\n\nEsto no se puede deshacer.")
            .setPositiveButton("Eliminar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    Song sonando = cancionActual();
                    boolean eraLaQueSuena = (sonando != null && sonando.path != null && sonando.path.equals(s.path));
                    if (eraLaQueSuena) {
                        try { if (mp != null) { mp.stop(); mp.reset(); } } catch (Exception e) {}
                        prepared = false; pintarPlay(false);
                    }
                    boolean borrado = false;
                    try { borrado = new File(s.path).delete(); } catch (Exception e) {}
                    if (borrado) {
                        cancionesCarpeta.remove(p);
                        for (int i = songs.size() - 1; i >= 0; i--) { if (songs.get(i).path != null && songs.get(i).path.equals(s.path)) songs.remove(i); }
                        construirOrden();
                        if (!eraLaQueSuena && sonando != null) { int ix = songs.indexOf(sonando); posEnOrden = (ix >= 0) ? order.indexOf(ix) : posEnOrden; }
                        adapter.notifyDataSetChanged();
                        actualizarHeaderLista();
                        Toast.makeText(MainActivity.this, "Canción eliminada del USB", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(MainActivity.this, "No se pudo borrar (¿USB de solo lectura?)", Toast.LENGTH_LONG).show();
                    }
                }
            }).setNegativeButton("Cancelar", null).show();
    }

    private void abrirCarpeta(int idx) {
        if (idx < 0 || idx >= carpetas.size()) return;
        carpetaAbierta = carpetas.get(idx);
        cancionesCarpeta = carpetaAbierta.songs;
        modo = 1;
        adapter.notifyDataSetChanged();
        list.setSelection(0);
        actualizarHeaderLista();
    }

    // Reproduce toda la carpeta abierta (en orden o aleatorio)
    private void reproducirCarpeta(boolean aleatorio) {
        if (cancionesCarpeta.isEmpty()) return;
        if (modoRadio) {
            int idx = aleatorio ? new java.util.Random().nextInt(cancionesCarpeta.size()) : 0;
            tocarEnRadio(cancionesCarpeta.get(idx));
            if (aleatorio) radioCmd("/api/cmd?a=modo&m=1"); else radioCmd("/api/cmd?a=modo&m=0");
            mostrarLista(false); return;
        }
        songs.clear();
        songs.addAll(cancionesCarpeta);
        shuffle = aleatorio; modoAleat = aleatorio ? 1 : 0;
        pintarShuffle();
        construirOrden();
        posEnOrden = 0;
        cargarYReproducir();
        mostrarLista(false);
    }

    // Reproduce una canción tocada dentro de la carpeta abierta
    private String dirDeRuta(String p) {
        if (p == null) return "";
        int i = p.lastIndexOf('/');
        return (i > 0) ? p.substring(0, i) : p;
    }
    // Todas las canciones que estan en el MISMO directorio (carpeta real) que sel, en orden por nombre de archivo
    private ArrayList<Song> cancionesDeLaCarpetaDe(Song sel) {
        ArrayList<Song> r = new ArrayList<Song>();
        if (sel == null) return r;
        String dir = dirDeRuta(sel.path);
        java.util.HashSet<String> vistos = new java.util.HashSet<String>();
        for (Carpeta c : carpetas) {
            if (c.esLista || c == carpetaBusqueda || c.songs == null) continue;
            for (Song s : c.songs) {
                if (s.path == null) continue;
                if (!dirDeRuta(s.path).equals(dir)) continue;
                if (vistos.contains(s.path)) continue;
                vistos.add(s.path); r.add(s);
            }
        }
        java.util.Collections.sort(r, new java.util.Comparator<Song>() {
            public int compare(Song a, Song b) {
                String pa = a.path != null ? a.path : ""; String pb = b.path != null ? b.path : "";
                return pa.compareToIgnoreCase(pb);
            }
        });
        if (r.isEmpty()) r.add(sel);
        return r;
    }
    private Carpeta carpetaRealDe(Song s) {
        if (s == null) return null;
        for (Carpeta c : carpetas) {
            if (c.esLista || c == carpetaBusqueda) continue;
            if (c.songs == null) continue;
            for (Song x : c.songs) {
                if (x == s) return c;
                if (x.path != null && s.path != null && x.path.equals(s.path)) return c;   // por ruta (robusto)
            }
        }
        return null;
    }
    private int indiceEnLista(ArrayList<Song> lista, Song sel) {
        if (lista == null || sel == null) return 0;
        for (int k = 0; k < lista.size(); k++) {
            Song x = lista.get(k);
            if (x == sel) return k;
            if (x != null && x.path != null && sel.path != null && x.path.equals(sel.path)) return k;
        }
        return 0;
    }
    private void reproducirLista(ArrayList<Song> lista, Song sel) {
        if (lista == null || lista.isEmpty()) return;
        int i = indiceEnLista(lista, sel);
        songs.clear(); songs.addAll(lista);   // la lista que SUENA (la visible no se toca)
        shuffle = false; modoAleat = 0;   // escoger una cancion: siguiente pista EN ORDEN
        try { pintarShuffle(); } catch (Exception e) {}
        construirOrden();
        reproducirCancion(i);
        mostrarLista(false);
        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
    }
    // Menu al tocar una cancion desde la BUSQUEDA: 2 opciones (esta carpeta / todo el artista)
    private void menuReproBusqueda(int idx) {
        if (modoRadio) { if (idx >= 0 && idx < cancionesCarpeta.size()) { tocarEnRadio(cancionesCarpeta.get(idx)); mostrarLista(false); } return; }
        if (idx < 0 || idx >= cancionesCarpeta.size()) return;
        final Song sel = cancionesCarpeta.get(idx);
        final float d = getResources().getDisplayMetrics().density;
        final String art = (sel.artist != null) ? sel.artist.trim() : "";
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(18*d); box.setPadding(pad, pad, pad, pad);
        box.setBackgroundColor(0xFF1C1C26);
        TextView t1 = new TextView(this);
        t1.setText(sel.title != null && sel.title.length()>0 ? sel.title : nombreDe(sel));
        t1.setTextColor(0xFFFFFFFF); t1.setTextSize(20); t1.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(t1);
        if (art.length() > 0) {
            TextView t2 = new TextView(this); t2.setText(art);
            t2.setTextColor(0xFF9A9AA8); t2.setTextSize(14);
            box.addView(t2);
        }
        TextView t3 = new TextView(this); t3.setText("¿Qué quieres reproducir?");
        t3.setTextColor(accent); t3.setTextSize(15); t3.setPadding(0,(int)(14*d),0,(int)(10*d));
        box.addView(t3);
        final android.app.AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();
        // Opcion 1: Esta carpeta
        android.widget.Button b1 = new android.widget.Button(this);
        b1.setText("▶  Esta carpeta");
        b1.setAllCaps(false); b1.setTextColor(0xFF1A1A1A); b1.setTextSize(17); b1.setTypeface(null, android.graphics.Typeface.BOLD);
        android.graphics.drawable.GradientDrawable g1 = new android.graphics.drawable.GradientDrawable();
        g1.setColor(accent); g1.setCornerRadius(12*d); b1.setBackgroundDrawable(g1);
        android.widget.LinearLayout.LayoutParams lp1 = new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (int)(56*d));
        lp1.setMargins(0,(int)(4*d),0,(int)(8*d)); b1.setLayoutParams(lp1);
        b1.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            reproducirLista(cancionesDeLaCarpetaDe(sel), sel);   // canciones del MISMO directorio, en orden
            dlg.dismiss();
        }});
        box.addView(b1);
        // Opcion 2: Todo el artista
        android.widget.Button b2 = new android.widget.Button(this);
        b2.setText("♫  Todo el artista");
        b2.setAllCaps(false); b2.setTextColor(0xFFF4F4F8); b2.setTextSize(17); b2.setTypeface(null, android.graphics.Typeface.BOLD);
        android.graphics.drawable.GradientDrawable g2 = new android.graphics.drawable.GradientDrawable();
        g2.setColor(0xFF33333F); g2.setCornerRadius(12*d); b2.setBackgroundDrawable(g2);
        android.widget.LinearLayout.LayoutParams lp2 = new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (int)(56*d));
        b2.setLayoutParams(lp2);
        b2.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){
            ArrayList<Song> delArtista = new ArrayList<Song>();
            String an = norm(art);
            for (Carpeta c : carpetas) {
                if (c.esLista || c == carpetaBusqueda) continue;
                for (Song s : c.songs) { if (s.artist != null && norm(s.artist).equals(an)) delArtista.add(s); }
            }
            if (delArtista.isEmpty()) delArtista.add(sel);
            reproducirLista(delArtista, sel);
            dlg.dismiss();
        }});
        box.addView(b2);
        dlg.show();
    }
    private void reproducirDeCarpeta(int idx) {
        if (idx < 0 || idx >= cancionesCarpeta.size()) return;
        if (modoRadio) { tocarEnRadio(cancionesCarpeta.get(idx)); mostrarLista(false); return; }
        songs.clear();
        songs.addAll(cancionesCarpeta);
        // al tocar una cancion de la carpeta: seguir con la PROXIMA en el orden de la carpeta (no aleatorio)
        shuffle = false; modoAleat = 0; try { pintarShuffle(); } catch (Exception e) {}
        construirOrden();
        reproducirCancion(idx);
        mostrarLista(false);
    }

    private void atrasEnLista() {
        if (modo == 1) { modo = 0; adapter.notifyDataSetChanged(); actualizarHeaderLista(); }
        else { mostrarLista(false); }
    }

    private void reproducirCancion(int songIndex) {
        int op = order.indexOf(songIndex);
        if (op < 0) { construirOrden(); op = order.indexOf(songIndex); }
        posEnOrden = op;
        cargarYReproducir();
    }

    private int erroresSeguidos = 0;
    // Si una cancion falla, pasar a la proxima (si fallan todas seguidas, parar para no quedarse en bucle)
    private void saltarPorError() {
        erroresSeguidos++;
        if (erroresSeguidos >= Math.max(1, songs.size())) { erroresSeguidos = 0; try { pintarPlay(false); } catch (Exception e) {} return; }
        handler.postDelayed(new Runnable(){ public void run(){ try { siguiente(false); } catch (Exception e) {} } }, 400);
    }
    // Volumen del REPRODUCTOR (0..1). El volumen del sistema lo ignora el radio Honda, por eso no se usa.
    private float volApp = -1f;
    private float volumenApp() {
        if (volApp < 0f) volApp = 1f;   // al abrir la app: siempre 100% del volumen de la perilla
        return volApp;
    }
    private void aplicarVolApp() { try { if (mp != null) { float v = volumenApp(); mp.setVolume(v, v); } } catch (Exception e) {} }
    private volatile long ultimoContactoCel = 0;
    private void restaurarVolumen(String motivo) {
        if (volumenApp() >= 0.999f) return;
        volApp = 1f;
        aplicarVolApp();
        try { Toast.makeText(this, motivo + ": volumen normal (100%)", Toast.LENGTH_LONG).show(); } catch (Exception e) {}
    }
    private final Runnable vigilaControl = new Runnable() { public void run() {
        try {
            if (volumenApp() < 0.999f) {
                // solo desconexiones reales: se apaga el celular/hotspot o se cae el WiFi (pantalla bloqueada NO cuenta)
                if (ipWifi() == null) restaurarVolumen("Se desconectó el celular");
            }
        } catch (Throwable e) {}
        try { pintarEstadoWifi(); } catch (Throwable e) {}
        handler.postDelayed(this, 5000);
    }};
    private void cambiarVolumen(boolean subir) {
        float v = volumenApp() + (subir ? 0.1f : -0.1f);
        v = Math.round(Math.max(0f, Math.min(1f, v)) * 10f) / 10f;   // pasos exactos de 10%
        volApp = v;
        aplicarVolApp();
    }
    private void cargarYReproducir() {
        if (posEnOrden < 0 || posEnOrden >= order.size()) return;
        final Song s = songs.get(order.get(posEnOrden));
        try {
            if (historial.isEmpty() || historial.get(historial.size() - 1) != s) historial.add(s);
            while (historial.size() > 60) historial.remove(0);
        } catch (Throwable e) {}
        prepared = false;
        cargaPendiente = false; handler.removeCallbacks(cargaDiferida);
        final int miCarga = ++cargaN;     // cada carga tiene su numero: avisos viejos del reproductor se ignoran
        detenerAnalizador();
        try {
            if (mp != null) { mp.reset(); }
            else {
                mp = new MediaPlayer();
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            mp.setDataSource(s.path);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer m) {
                    if (miCarga != cargaN) return;   // llego tarde: ya se pidio otra cancion
                    reintentoPos = -1;
                    prepared = true;
                    aplicarVolApp();
                    seek.setMax(m.getDuration());
                    txtDur.setText(fmt(m.getDuration()));
                    configurarEq();
                    if (posGuardadaMs > 0) { try { m.seekTo(posGuardadaMs); seek.setProgress(posGuardadaMs); txtCur.setText(fmt(posGuardadaMs)); } catch (Exception e) {} posGuardadaMs = 0; }
                    if (noAutoStart || guia != null) { noAutoStart = false; if (guia == null) pintarPlay(false); }   // con la guia sonando, la musica espera
                    else { pedirFoco(); m.start(); pintarPlay(true); handler.post(actualizador); }
                    attachVisualizer();
                    iniciarAnalizador(s.path);
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer m) { if (miCarga != cargaN || !prepared) return; erroresSeguidos = 0; siguiente(true); }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                public boolean onError(MediaPlayer m, int what, int extra) {
                    if (miCarga != cargaN) return true;   // error de una cancion vieja: no saltar
                    // al cambiar rapido el reproductor a veces da un error falso: se reintenta 1 vez la MISMA antes de saltar
                    if (reintentoPos != posEnOrden) {
                        reintentoPos = posEnOrden;
                        handler.postDelayed(new Runnable(){ public void run(){ try { if (miCarga == cargaN) cargarYReproducir(); } catch (Throwable e) {} } }, 350);
                        return true;
                    }
                    saltarPorError(); return true;
                }
            });
            mp.prepareAsync();
        } catch (Exception e) {
            Toast.makeText(this, "No se pudo reproducir: " + s.title + " (pasando a la próxima)", Toast.LENGTH_SHORT).show();
            saltarPorError();
            return;
        }
        txtTitle.setText(s.title);
        txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
        cargarMetadatosActual(s);
        pintarFav();
        if (optAuto && hayInternet()) descargarArtDe(s);
        prefs.edit().putString("lastPath", s.path).apply();
        adapter.notifyDataSetChanged();
        prefs.edit().putInt("last", order.get(posEnOrden)).apply();
    }

    private void toggle() {
        if (modoRadio) { radioCmd("/api/cmd?a=toggle"); return; }
        if (mp == null || !prepared) {
            if (!songs.isEmpty()) { if (posEnOrden < 0) posEnOrden = 0; cargarYReproducir(); }
            return;
        }
        if (mp.isPlaying()) { mp.pause(); pintarPlay(false); }
        else { pedirFoco(); mp.start(); pintarPlay(true); handler.post(actualizador); }
    }

    private int cargaN = 0, reintentoPos = -1;
    private boolean cargaPendiente = false;
    private final Runnable cargaDiferida = new Runnable() { public void run() { if (cargaPendiente) { cargaPendiente = false; cargarYReproducir(); } } };
    // cambio pedido por el usuario: se espera un momentito; si toca varias veces seguidas se carga SOLO la ultima
    // (el radio no se traba abriendo y cerrando canciones a medias)
    private void cargarPronto() {
        cargaPendiente = true;
        try { Song s = songs.get(order.get(posEnOrden)); txtTitle.setText(s.title); txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido"); } catch (Throwable e) {}
        handler.removeCallbacks(cargaDiferida);
        handler.postDelayed(cargaDiferida, 180);
    }
    private void siguiente(boolean auto) {
        if (modoRadio) { if (!auto) radioCmd("/api/cmd?a=next"); return; }
        if (order.isEmpty()) return;
        if (repeat == 1 && auto) { if (mp != null) { mp.seekTo(0); mp.start(); } return; }   // Repite la misma
        if (posEnOrden < order.size() - 1) posEnOrden++;
        else posEnOrden = 0;   // termino la carpeta: vuelve a la primera y sigue sonando
        animDir = 1;
        if (auto) cargarYReproducir(); else cargarPronto();
    }

    // historial de lo que de verdad sono: "anterior" vuelve a ESA cancion (aunque este en aleatorio)
    private final ArrayList<Song> historial = new ArrayList<Song>();
    private void anterior() {
        if (modoRadio) { radioCmd("/api/cmd?a=prev"); return; }
        if (order.isEmpty()) return;
        // 1er toque: si la cancion ya va avanzada (mas de 3 s), vuelve al principio de la misma
        try { if (!cargaPendiente && mp != null && prepared && mp.getCurrentPosition() > 3000) { mp.seekTo(0); try { if (analizador != null) analizador.saltoA(0); } catch (Throwable e) {} return; } } catch (Throwable e) {}
        // 2do toque (o si recien empezo): la cancion que sono antes
        while (historial.size() >= 2) {
            historial.remove(historial.size() - 1);                 // la que suena ahora
            Song prev = historial.get(historial.size() - 1);
            int ix = indiceEnLista(songs, prev);
            int p = (ix >= 0) ? order.indexOf(ix) : -1;
            if (p >= 0) {
                historial.remove(historial.size() - 1);             // se vuelve a anotar al cargarla
                posEnOrden = p; animDir = -1;
                cargarPronto();
                return;
            }
        }
        if (posEnOrden > 0) posEnOrden--; else posEnOrden = order.size() - 1;
        animDir = -1;
        cargarPronto();
    }

    private int tickGuardar = 0;
    private final Runnable actualizador = new Runnable() {
        public void run() {
            if (mp != null && prepared && mp.isPlaying()) {
                int cp = mp.getCurrentPosition();
                seek.setProgress(cp);
                txtCur.setText(fmt(cp));
                if (++tickGuardar >= 4) { tickGuardar = 0; try { prefs.edit().putInt("lastPos", cp).apply(); } catch (Exception e) {} }  // guardar dónde va cada ~2s
            }
            try { if (efectoModo == 7) actualizarLetraLinea(); } catch (Exception e) {}
            handler.postDelayed(this, 500);
        }
    };

    private void cargarEqGuardado() {
        String g = prefs.getString("eqBands", null);
        if (g != null) {
            try {
                String[] parts = g.split(",");
                eqLevels = new short[parts.length];
                for (int i = 0; i < parts.length; i++) eqLevels[i] = (short) Integer.parseInt(parts[i]);
            } catch (Exception e) { eqLevels = null; }
        }
    }

    private void aplicarPresetLatino(String nombre) {
        if (eq == null) return;
        try {
            short bands = eq.getNumberOfBands();
            short[] range = eq.getBandLevelRange();
            short min = range[0], max = range[1];
            for (short b = 0; b < bands; b++) {
                int f = eq.getCenterFreq(b) / 1000; // Hz
                int mB = ganLatino(nombre, f);
                if (mB < min) mB = min; if (mB > max) mB = max;
                eq.setBandLevel(b, (short) mB);
            }
        } catch (Exception e) {}
    }
    private int ganLatino(String g, int f) {
        // ganancias en milibelios (100 mB = 1 dB)
        if (g.equals("Bachata")) {
            if (f < 80) return 300; if (f < 250) return 200; if (f < 600) return -150;
            if (f < 1500) return 0; if (f < 4000) return 350; if (f < 9000) return 450; return 350;
        } else if (g.equals("Merengue")) {
            if (f < 80) return 450; if (f < 250) return 300; if (f < 600) return -100;
            if (f < 1500) return 100; if (f < 4000) return 250; if (f < 9000) return 400; return 300;
        } else if (g.equals("Salsa")) {
            if (f < 80) return 250; if (f < 250) return 150; if (f < 600) return 0;
            if (f < 1500) return 250; if (f < 4000) return 300; if (f < 9000) return 300; return 200;
        }
        return 0;
    }
    private void configurarEq() {
        try {
            if (eq != null) { eq.release(); eq = null; }
            eq = new Equalizer(0, mp.getAudioSessionId());
            eq.setEnabled(eqEnabled);
            short bands = eq.getNumberOfBands();
            if (eqLevels != null && eqLevels.length == bands) {
                for (short b = 0; b < bands; b++) eq.setBandLevel(b, eqLevels[b]);
            }
        } catch (Exception e) { eq = null; }
    }

    private void mostrarEq() {
        if (mp == null || !prepared || eq == null) {
            Toast.makeText(this, "Pon una cancion primero para usar el ecualizador", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            final short bands = eq.getNumberOfBands();
            final short[] range = eq.getBandLevelRange();
            final short min = range[0], max = range[1];

            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (16 * getResources().getDisplayMetrics().density);
            root.setPadding(pad, pad, pad, pad);

            final CheckBox chk = new CheckBox(this);
            chk.setText("Ecualizador activado");
            chk.setTextColor(Color.WHITE);
            chk.setChecked(eqEnabled);
            root.addView(chk);

            final ArrayList<String> presets = new ArrayList<String>();
            presets.add("Personalizado");
            presets.add("Bachata");
            presets.add("Merengue");
            presets.add("Salsa");
            final short nPre = eq.getNumberOfPresets();
            for (short i = 0; i < nPre; i++) presets.add(eq.getPresetName(i));
            final Spinner sp = new Spinner(this);
            ArrayAdapter<String> pa = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, presets);
            sp.setAdapter(pa);
            root.addView(sp);

            final SeekBar[] sliders = new SeekBar[bands];
            for (short b = 0; b < bands; b++) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);

                TextView lbl = new TextView(this);
                int freq = eq.getCenterFreq(b) / 1000;
                lbl.setText(freq >= 1000 ? (freq / 1000) + "k" : freq + "");
                lbl.setTextColor(0xFF8B8B9A);
                lbl.setWidth((int) (48 * getResources().getDisplayMetrics().density));

                final SeekBar sb = new SeekBar(this);
                sb.setMax(max - min);
                sb.setProgress(eq.getBandLevel(b) - min);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                sb.setLayoutParams(lp);
                final short band = b;
                sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                        if (!fromUser) return;
                        try { eq.setBandLevel(band, (short) (p + min)); } catch (Exception e) {}
                        sp.setSelection(0);
                    }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                });
                sliders[b] = sb;
                row.addView(lbl);
                row.addView(sb);
                root.addView(row);
            }

            chk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean isChecked) {
                    eqEnabled = isChecked;
                    try { eq.setEnabled(isChecked); } catch (Exception e) {}
                }
            });

            sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                public void onItemSelected(AdapterView<?> parent, View v, int position, long idd) {
                    if (position == 0) return;
                    try {
                        if (!eqEnabled) { eqEnabled = true; chk.setChecked(true); try { eq.setEnabled(true); } catch (Exception e2) {} }
                        if (position >= 1 && position <= 3) {
                            aplicarPresetLatino((String) parent.getItemAtPosition(position));
                        } else {
                            eq.usePreset((short) (position - 4));
                        }
                        for (short b = 0; b < bands; b++) sliders[b].setProgress(eq.getBandLevel(b) - min);
                    } catch (Exception e) {}
                }
                public void onNothingSelected(AdapterView<?> parent) {}
            });

            AlertDialog.Builder db = new AlertDialog.Builder(this);
            db.setTitle("Ecualizador");
            db.setView(root);
            db.setPositiveButton("Guardar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    try {
                        StringBuilder sb = new StringBuilder();
                        eqLevels = new short[bands];
                        for (short b = 0; b < bands; b++) {
                            eqLevels[b] = eq.getBandLevel(b);
                            if (b > 0) sb.append(",");
                            sb.append((int) eqLevels[b]);
                        }
                        prefs.edit().putString("eqBands", sb.toString()).putBoolean("eqOn", eqEnabled).apply();
                    } catch (Exception e) {}
                }
            });
            db.setNegativeButton("Cerrar", null);
            db.show();
        } catch (Exception e) {
            Toast.makeText(this, "Este equipo no permite el ecualizador", Toast.LENGTH_SHORT).show();
        }
    }

    private void mostrarPane(int p) {
        paneReproduciendo.setVisibility(p == 0 ? View.VISIBLE : View.GONE);
        paneLista.setVisibility(p == 1 ? View.VISIBLE : View.GONE);
        paneAjustes.setVisibility(p == 2 ? View.VISIBLE : View.GONE);
        paneExplorar.setVisibility(p == 3 ? View.VISIBLE : View.GONE);
        try { mostrarTeclado(false); if (etBuscarRef != null) etBuscarRef.clearFocus(); } catch (Exception e) {}   // el teclado NO se abre solo al entrar

    }
    private void mostrarLista(boolean ver) { mostrarPane(ver ? 1 : 0); }

    // ===== GUIA DE INICIO (pantalla animada con los pasos para configurar) =====
    private GuiaView guia = null;
    private void mostrarGuia() {
        if (guia != null) return;
        try {
            // la guia "suena" dentro del reproductor: la musica real se pausa y la barra de abajo maneja la guia
            try { if (mp != null && prepared && mp.isPlaying()) { mp.pause(); } } catch (Throwable e) {}
            guiaAntes = new Object[]{ txtTitle.getText(), txtArtist.getText(), txtCur.getText(), txtDur.getText(), seek.getMax(), seek.getProgress() };
            guiaPausaPintada = null;
            try { mostrarPane(0); } catch (Throwable e) {}
            guia = new GuiaView(this, new GuiaView.Fin() {
                public void terminada() { cerrarGuia(); }
                public String accion(String que) { return accionGuia(que); }
                public void progreso(int paso, long ms, long total, boolean pausado) { progresoGuia(paso, ms, total, pausado); }
            });
            guia.setDentro(true);
            View ancla = findViewById(R.id.btnAjustes);
            android.view.ViewGroup raiz = (android.view.ViewGroup) ancla.getParent();   // zona de la caratula, encima de ella y debajo de los botones
            raiz.addView(guia, raiz.indexOfChild(ancla), new android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            try { findViewById(R.id.btnVis).setVisibility(View.GONE); } catch (Throwable e) {}
            txtTitle.setText("Guía de inicio");
            txtArtist.setText("Sonido JFV · Bienvenido");
            seek.setMax((int) GuiaView.total()); seek.setProgress(0);
            txtCur.setText("0:00"); txtDur.setText(fmt((int) GuiaView.total()));
            pintarPlay(true);
            android.view.animation.AlphaAnimation a = new android.view.animation.AlphaAnimation(0f, 1f); a.setDuration(400); guia.startAnimation(a);
        } catch (Throwable e) { guia = null; }
    }
    private Object[] guiaAntes = null;
    private Boolean guiaPausaPintada = null;
    private boolean escucharAlCerrar = false;
    private int autoPlayIntentos = 0;
    private boolean guiaSinAuto = false;
    // espera a que el USB termine de cargar (primera vez) y entonces empieza a sonar
    private final Runnable autoPlayGuia = new Runnable() { public void run() {
        try {
            if (guia != null) return;
            if (mp != null && prepared && mp.isPlaying()) return;   // ya suena
            if (!songs.isEmpty()) { noAutoStart = false; toggle(); return; }
            if (++autoPlayIntentos < 30) handler.postDelayed(this, 1000);   // hasta ~30 s esperando la musica
        } catch (Throwable e) {}
    }};
    private static final String[] GUIA_PASOS = { "Bienvenido", "Paso 1 de 7 · Memoria USB", "Paso 2 de 7 · Cómo suena", "Paso 3 de 7 · Canciones y búsqueda",
        "Paso 4 de 7 · Favoritas y listas", "Paso 5 de 7 · Vistas y ecualizador", "Paso 6 de 7 · Carátulas", "Paso 7 de 7 · Control del celular", "Todo listo" };
    // la barra de abajo muestra la guia como si fuera una cancion sonando
    private void progresoGuia(int paso, long ms, long total, boolean pausado) {
        if (guia == null) return;
        try {
            txtTitle.setText("Guía de inicio");
            txtArtist.setText("Sonido JFV · " + GUIA_PASOS[Math.max(0, Math.min(GUIA_PASOS.length - 1, paso))]);
            if (seek.getMax() != (int) total) seek.setMax((int) total);
            if (!seek.isPressed()) { seek.setProgress((int) ms); txtCur.setText(fmt((int) ms)); }
            txtDur.setText(fmt((int) total));
            if (guiaPausaPintada == null || guiaPausaPintada.booleanValue() != pausado) { guiaPausaPintada = pausado; pintarPlay(!pausado); }
        } catch (Throwable e) {}
    }
    private void playPausaGuiaQuieta() { try { if (guia != null && !guia.estaPausado()) guia.playPausa(); } catch (Throwable e) {} }
    // lo que pasa al tocar cada cosa dentro de la guia: hace la funcion de verdad
    private String accionGuia(String que) {
        try {
            if ("play".equals(que)) {
                if (songs.isEmpty() && mp == null) return "Primero carga la música del USB";
                boolean antes = mp != null && prepared && mp.isPlaying();
                toggle();
                return antes ? "En pausa" : "Sonando";
            }
            if ("siguiente".equals(que)) { siguiente(false); return "Siguiente canción"; }
            if ("anterior".equals(que)) { anterior(); return "Canción anterior"; }
            if ("modo".equals(que)) {
                ciclarAleatorio();
                return modoAleat == 2 ? "Aleat. todo USB" : modoAleat == 1 ? "Aleat. carpeta" : "En orden";
            }
            if ("repetir".equals(que)) {
                repeat = (repeat == 1) ? 0 : 1; pintarRepeat();
                return repeat == 1 ? "Repite 1" : "Sigue";
            }
            if ("usb".equals(que)) {
                detectarYEnfocarUsb();
                handler.postDelayed(new Runnable(){ public void run(){
                    try {
                        if (guia == null) return;
                        int n = totalCanciones();
                        guia.aviso(n > 0 ? "Listo: " + n + " canciones en el USB" : "No encontré música en el USB");
                    } catch (Throwable e) {}
                }}, 3500);
                return "Buscando música en el USB…";
            }
            if ("carpeta".equals(que)) {
                guiaSinAuto = true;   // va a escoger carpeta: no arrancar musica todavia
                cerrarGuia();
                handler.postDelayed(new Runnable(){ public void run(){ try { abrirExplorador(); } catch (Throwable e) {} }}, 350);
                return null;
            }
            if ("wifi".equals(que)) { alternarServidorWifi(); return "Control del celular encendido"; }
            if ("canciones".equals(que) || "voz".equals(que)) {
                final boolean voz = "voz".equals(que);
                guiaSinAuto = true; cerrarGuia();
                handler.postDelayed(new Runnable(){ public void run(){ try { mostrarLista(true); if (voz) buscarPorVoz(); } catch (Throwable e) {} }}, 350);
                return null;
            }
            if ("fav".equals(que)) {
                if (cancionActual() == null) return "Pon una canción y toca ★";
                toggleFav(); return "★ Favoritas actualizadas";
            }
            if ("lista".equals(que)) return cancionActual() == null ? "Pon una canción y toca + Lista" : "Toca + Lista abajo, junto a ★";
            if ("vista".equals(que)) {
                findViewById(R.id.btnVis).performClick();
                return efectoModo == 6 ? "Vista: disco girando" : efectoModo == 7 ? "Vista: letras" : efectoModo == 4 ? "Vista: sin efectos" : "Vista: barras con carátula";
            }
            if ("eq".equals(que)) {
                if (mp == null || !prepared || eq == null) return "Pon una canción para usar el EQ";
                playPausaGuiaQuieta(); mostrarEq(); return null;
            }
            if ("caratulas".equals(que)) {
                guiaSinAuto = true; cerrarGuia();
                handler.postDelayed(new Runnable(){ public void run(){ try { mostrarPane(2); abrirSeccionAjustes(R.id.secCaratulas, "Carátulas"); } catch (Throwable e) {} }}, 350);
                return null;
            }
            if ("escuchar".equals(que)) { escucharAlCerrar = true; return null; }   // suena al cerrar la guia
        } catch (Throwable e) { return "No se pudo hacer ahora"; }
        return null;
    }
    private void cerrarGuia() {
        try { prefs.edit().putBoolean("guiaVista", true).apply(); } catch (Throwable e) {}   // ya no vuelve a salir sola
        if (guia == null) return;
        final GuiaView g = guia; guia = null;
        // devuelve la barra de abajo a como estaba
        try {
            try { findViewById(R.id.btnVis).setVisibility(View.VISIBLE); } catch (Throwable e) {}
            Song act = null;
            try { if (posEnOrden >= 0 && posEnOrden < order.size()) act = songs.get(order.get(posEnOrden)); } catch (Throwable e) {}
            if (act != null && mp != null && prepared) {
                txtTitle.setText(act.title);
                txtArtist.setText(act.artist != null && act.artist.length() > 0 ? act.artist : "Desconocido");
                seek.setMax(mp.getDuration()); seek.setProgress(mp.getCurrentPosition());
                txtCur.setText(fmt(mp.getCurrentPosition())); txtDur.setText(fmt(mp.getDuration()));
            } else if (guiaAntes != null) {
                txtTitle.setText((CharSequence) guiaAntes[0]); txtArtist.setText((CharSequence) guiaAntes[1]);
                txtCur.setText((CharSequence) guiaAntes[2]); txtDur.setText((CharSequence) guiaAntes[3]);
                seek.setMax((Integer) guiaAntes[4]); seek.setProgress((Integer) guiaAntes[5]);
            }
            guiaAntes = null;
            pintarPlay(mp != null && prepared && mp.isPlaying());
        } catch (Throwable e) {}
        // al cerrar la guia (como sea que se cierre) la musica arranca sola: auto play
        escucharAlCerrar = false;
        autoPlayIntentos = 0;
        handler.removeCallbacks(autoPlayGuia);
        if (!guiaSinAuto) handler.postDelayed(autoPlayGuia, 350);
        guiaSinAuto = false;
        try {
            android.view.animation.AlphaAnimation a = new android.view.animation.AlphaAnimation(1f, 0f); a.setDuration(300);
            a.setAnimationListener(new android.view.animation.Animation.AnimationListener() {
                public void onAnimationStart(android.view.animation.Animation x) {}
                public void onAnimationRepeat(android.view.animation.Animation x) {}
                public void onAnimationEnd(android.view.animation.Animation x) { handler.post(new Runnable(){ public void run(){ try { ((android.view.ViewGroup) g.getParent()).removeView(g); } catch (Throwable e) {} } }); }
            });
            g.startAnimation(a);
        } catch (Throwable e) { try { ((android.view.ViewGroup) g.getParent()).removeView(g); } catch (Throwable e2) {} }
        try { mostrarPane(0); } catch (Throwable e) {}
    }
    @Override
    public void onBackPressed() {
        if (guia != null) { cerrarGuia(); return; }
        View pv = findViewById(R.id.paneVideo);
        if (pv != null && pv.getVisibility() == View.VISIBLE) { cerrarVideo(); return; }
        if (paneAjustes != null && paneAjustes.getVisibility() == View.VISIBLE && enSeccionAjustes) { mostrarMenuAjustes(); return; }
        if (paneExplorar != null && paneExplorar.getVisibility() == View.VISIBLE) { mostrarPane(2); return; }
        if (paneAjustes != null && paneAjustes.getVisibility() == View.VISIBLE) { mostrarPane(0); return; }
        if (paneLista != null && paneLista.getVisibility() == View.VISIBLE) { atrasEnLista(); return; }
        super.onBackPressed();
    }

    // ---------- Ajustes ----------
    private boolean hayInternet() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) { return true; }
    }
    private boolean enSeccionAjustes = false;
    private void mostrarMenuAjustes() {
        enSeccionAjustes = false;
        try { findViewById(R.id.menuAjustes).setVisibility(View.VISIBLE); } catch (Exception e) {}
        int[] secs = { R.id.secMusica, R.id.secCaratulas, R.id.secApariencia, R.id.secReproduccion, R.id.secWifi };
        for (int id : secs) { try { findViewById(id).setVisibility(View.GONE); } catch (Exception e) {} }
        try { ((TextView) findViewById(R.id.tituloAjustes)).setText("Configuración"); } catch (Exception e) {}
        try { ((Button) findViewById(R.id.btnCerrarAjustes)).setText("‹ Reproduciendo"); } catch (Exception e) {}
    }
    private void abrirSeccionAjustes(int secId, String titulo) {
        enSeccionAjustes = true;
        try { findViewById(R.id.menuAjustes).setVisibility(View.GONE); } catch (Exception e) {}
        int[] secs = { R.id.secMusica, R.id.secCaratulas, R.id.secApariencia, R.id.secReproduccion, R.id.secWifi };
        for (int id : secs) { try { findViewById(id).setVisibility(id == secId ? View.VISIBLE : View.GONE); } catch (Exception e) {} }
        try { ((TextView) findViewById(R.id.tituloAjustes)).setText(titulo); } catch (Exception e) {}
        try { ((Button) findViewById(R.id.btnCerrarAjustes)).setText("‹ Menú"); } catch (Exception e) {}
    }
    private void pintarAjustes() {
        try { TextView tv = (TextView) findViewById(R.id.txtEqEstado); if (tv != null) tv.setText(eqEstado.length() > 0 ? eqEstado : "Pon a sonar una canción para ver el estado"); } catch (Throwable e) {}
        pintarEstadoWifi();
        TextView tv = (TextView) findViewById(R.id.txtCarpetaVinc);
        Button bd = (Button) findViewById(R.id.btnDesvincular);
        if (carpetaVinculada != null) { tv.setText("Carpeta: " + carpetaVinculada); bd.setVisibility(View.VISIBLE); }
        else { tv.setText("(sin vincular — muestra toda la música)"); bd.setVisibility(View.GONE); }
        TextView net = (TextView) findViewById(R.id.txtNet);
        net.setText(hayInternet() ? "Internet: conectado" : "Internet: sin conexión");
    }

    // ---------- Explorador de carpetas ----------

    private void pintarExplorador() {
        expItems.clear(); expDirs.clear();
        TextView ruta = (TextView) findViewById(R.id.txtRutaActual);
        // PANTALLA DE UNIDADES: al abrir, mostrar todas (USB, interno) para que el usuario elija facil
        if (expEnRaices || expActual == null) {
            expEnRaices = true;
            ruta.setText("Elige una unidad (toca tu USB)");
            ArrayList<File> uni = unidadesDetectadas();
            for (File u : uni) { expItems.add(etiquetaUnidad(u)); expDirs.add(u); }
            if (expItems.isEmpty()) { expItems.add("(No se detectaron unidades)"); expDirs.add(null); }
            expAdapter.notifyDataSetChanged();
            listExplorar.setSelection(0);
            return;
        }
        ruta.setText(expActual != null ? expActual.getAbsolutePath() : "/");
        File parent = expActual != null ? expActual.getParentFile() : null;
        // "subir": si ya estamos en una raiz de unidad, subir vuelve a la lista de unidades
        expItems.add(".. (subir)"); expDirs.add(parent);
        File[] hijos = null;
        try { hijos = expActual.listFiles(); } catch (Exception e) {}
        if (hijos != null) {
            Arrays.sort(hijos, new Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
            });
            for (File f : hijos) {
                try { if (f.isDirectory() && !f.getName().startsWith(".")) { expItems.add("[carpeta]  " + f.getName()); expDirs.add(f); } } catch (Exception e) {}
            }
        }
        expAdapter.notifyDataSetChanged();
        listExplorar.setSelection(0);
    }
    private void navegarExplorador(int pos) {
        if (pos < 0 || pos >= expDirs.size()) return;
        File destino = expDirs.get(pos);
        if (expEnRaices) {
            // estabamos en la lista de unidades -> entrar a la unidad elegida
            if (destino == null) return;
            expEnRaices = false;
            expActual = destino;
            pintarExplorador();
            return;
        }
        if (destino == null) {
            // "subir" desde la raiz de una unidad -> volver a la lista de unidades
            expEnRaices = true;
            expActual = null;
            pintarExplorador();
            return;
        }
        expActual = destino;
        pintarExplorador();
    }
    private void usarCarpeta() {
        if (expEnRaices || expActual == null) { Toast.makeText(this, "Entra a la carpeta de tu música primero", Toast.LENGTH_SHORT).show(); return; }
        carpetaVinculada = expActual.getAbsolutePath();
        prefs.edit().putString("carpetaVinc", carpetaVinculada).apply();
        Toast.makeText(this, "Carpeta vinculada", Toast.LENGTH_SHORT).show();
        escanearMusica();
        mostrarPane(1);
    }

    // ---------- Descargar carátulas (iTunes) ----------
    private void descargarFaltantes() {
        final TextView prog = (TextView) findViewById(R.id.txtProgArt);
        if (!hayInternet()) { prog.setText("No hay internet"); return; }
        if (descargaEnCurso) return;
        descargaEnCurso = true;
        prog.setText("Buscando canciones sin carátula…");
        new Thread(new Runnable() {
            public void run() {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                try { Thread.sleep(1500); } catch (Exception e) {}   // respiro para que la música/UI arranquen fluido
                try {
                    final ArrayList<Song> todas = new ArrayList<Song>();
                    for (Carpeta c : carpetas) todas.addAll(c.songs);
                    int ok = 0;
                    for (int i = 0; i < todas.size(); i++) {
                        final Song s = todas.get(i); final int idx = i + 1; final int tot = todas.size();
                        runOnUiThread(new Runnable(){ public void run(){ prog.setText("Buscando " + idx + "/" + tot + "…"); }});
                        boolean cacheada; synchronized (artCache) { cacheada = artCache.containsKey(s.path); }
                        if (cacheada || tieneArtEmbebida(s)) continue;
                        byte[] img = descargarArt(s);
                        if (img != null) {
                            synchronized (artCache) { artCache.put(s.path, img); }
                            if (optEmbed) embedArt(s, img);
                            ok++;
                            final Song ss = s;
                            runOnUiThread(new Runnable(){ public void run(){ refrescarSiActual(ss); }});
                        }
                        try { Thread.sleep(300); } catch (Exception e) {}
                    }
                    final int fok = ok;
                    runOnUiThread(new Runnable(){ public void run(){ prog.setText(fok + " carátula(s) agregada(s)"); }});
                } finally {
                    descargaEnCurso = false;   // siempre se libera, aunque haya error
                }
            }
        }).start();
    }
    private boolean tieneArtEmbebida(Song s) {
        try { MediaMetadataRetriever r = new MediaMetadataRetriever(); r.setDataSource(s.path); byte[] p = r.getEmbeddedPicture(); try{r.release();}catch(Exception e){} return p != null; }
        catch (Exception e) { return false; }
    }
    private void refrescarSiActual(Song s) {
        if (posEnOrden >= 0 && posEnOrden < order.size() && order.get(posEnOrden) < songs.size()
            && songs.get(order.get(posEnOrden)).path.equals(s.path)) { cargarMetadatosActual(s); }
    }
    private byte[] descargarArt(Song s) {
        java.util.ArrayList<String> terminos = terminosBusqueda(s);
        // Probar cada término en iTunes y Deezer (del más específico al más simple)
        for (int i = 0; i < terminos.size(); i++) {
            String q = terminos.get(i);
            byte[] r = artDeItunes(q); if (r != null) return r;
            r = artDeDeezer(q);        if (r != null) return r;
        }
        // MusicBrainz al final (más lento), solo con el mejor término
        if (!terminos.isEmpty()) { byte[] r = artDeMusicBrainz(terminos.get(0)); if (r != null) return r; }
        return null;
    }
    // Arma varias búsquedas posibles, de la más precisa a la más simple
    // Devuelve el nombre para partir por guión: quita extensión y número de pista, PERO conserva los "-"
    private String nombreParaPartir(Song s) {
        String n = (s.title != null && s.title.trim().length() > 0) ? s.title : nombreDe(s);
        if (n == null) return "";
        int dot = n.lastIndexOf('.');
        if (dot > 0 && (n.length() - dot) <= 5) n = n.substring(0, dot);
        n = n.replaceAll("^\\s*\\d{1,3}\\s*[-_.)]+\\s*", "");   // quitar "01 - " del inicio
        n = n.replace('_', ' ');
        return n.trim();
    }
    private java.util.ArrayList<String> terminosBusqueda(Song s) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
        String art = (s.artist != null && !s.artist.equalsIgnoreCase("Desconocido")) ? limpiarBusqueda(s.artist) : "";
        String titLimpio = limpiarBusqueda(s.title);

        // 1) Estructura del archivo "Artista - Canción": izquierda = ARTISTA, derecha = CANCIÓN
        String base = nombreParaPartir(s);
        if (base.indexOf("-") >= 0) {
            String[] pz = base.split("\\s*-\\s*");
            if (pz.length >= 2) {
                String artistaIzq = limpiarBusqueda(pz[0]);                 // izquierda
                String cancionDer = limpiarBusqueda(pz[pz.length - 1]);     // derecha
                if (artistaIzq.length() > 0 && cancionDer.length() > 0) set.add(artistaIzq + " " + cancionDer); // artista + canción (lo más preciso)
                if (cancionDer.length() > 0) set.add(cancionDer);           // solo la canción
                if (artistaIzq.length() > 0) set.add(artistaIzq);          // solo el artista
            }
        }
        // 2) De los tags reales (si existen)
        if (art.length() > 0 && titLimpio.length() > 0) set.add(art + " " + titLimpio);
        if (s.album != null && s.album.length() > 0 && art.length() > 0) set.add(art + " " + limpiarBusqueda(s.album));
        if (titLimpio.length() > 0) set.add(titLimpio);
        // 3) nombre completo limpio como último recurso
        String fileLimpio = limpiarBusqueda(nombreDe(s));
        if (fileLimpio.length() > 0) set.add(fileLimpio);

        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (String q : set) { if (q != null && q.trim().length() >= 3 && out.size() < 6) out.add(q.trim()); }
        return out;
    }
    // Limpia un texto para buscar: quita nº de pista, extensión, (adornos), y palabras de ruido
    private String limpiarBusqueda(String n) {
        if (n == null) return "";
        String x = n;
        int dot = x.lastIndexOf('.');
        if (dot > 0 && (x.length() - dot) <= 5) x = x.substring(0, dot);       // quitar .mp3
        x = x.replaceAll("^\\s*\\d{1,3}\\s*[-_.)]+\\s*", "");                    // quitar "01 - ", "07-", "12."
        x = x.replaceAll("\\([^)]*\\)", " ").replaceAll("\\[[^\\]]*\\]", " ");    // quitar (en vivo) [video]
        x = x.replace('_', ' ').replace('-', ' ');
        x = x.replaceAll("(?i)\\d+\\s*kbps", " ");                                // 320kbps, 128 kbps
        x = x.replaceAll("(?i)\\b(official|oficial|video|audio|lyrics?|letra|hd|hq|4k|en vivo|live|version|remaster(ed|izado)?|full|mp3|mp4|kbps|descargar|descarga|www|com|net|online|gratis|calidad|estreno|completa|original)\\b", " ");
        x = x.replaceAll("\\s+", " ").trim();
        return x;
    }
    private String pxCal() { return optCalidad.equals("maxima") ? "1200x1200" : optCalidad.equals("normal") ? "300x300" : "600x600"; }
    private byte[] artDeItunes(String term) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            // HTTP primero (el radio viejo no puede con el TLS moderno); HTTPS de respaldo
            String json = httpGet("http://itunes.apple.com/search?media=music&entity=song&limit=1&term=" + q);
            if (json == null) json = httpGet("https://itunes.apple.com/search?media=music&entity=song&limit=1&term=" + q);
            if (json == null) return null;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("results");
            if (arr == null || arr.length() == 0) return null;
            String art = arr.getJSONObject(0).optString("artworkUrl100", "");
            if (art.length() == 0) return null;
            art = art.replace("100x100", pxCal());
            String artHttp = art.startsWith("https://") ? "http://" + art.substring(8) : art;
            byte[] img = httpGetBytes(artHttp);
            if (img == null && !artHttp.equals(art)) img = httpGetBytes(art);  // respaldo HTTPS
            return img;
        } catch (Exception e) { return null; }
    }
    private byte[] artDeDeezer(String term) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("http://api.deezer.com/search?limit=1&q=" + q);
            if (json == null) json = httpGet("https://api.deezer.com/search?limit=1&q=" + q);
            if (json == null) return null;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("data");
            if (arr == null || arr.length() == 0) return null;
            org.json.JSONObject alb = arr.getJSONObject(0).optJSONObject("album");
            if (alb == null) return null;
            String key = optCalidad.equals("maxima") ? "cover_xl" : optCalidad.equals("normal") ? "cover_medium" : "cover_big";
            String art = alb.optString(key, alb.optString("cover_big", alb.optString("cover", "")));
            if (art.length() == 0) return null;
            String artHttp = art.startsWith("https://") ? "http://" + art.substring(8) : art;
            byte[] img = httpGetBytes(artHttp);
            if (img == null && !artHttp.equals(art)) img = httpGetBytes(art);  // respaldo HTTPS
            return img;
        } catch (Exception e) { return null; }
    }
    private byte[] artDeMusicBrainz(String term) {
        try {
            String url = "https://musicbrainz.org/ws/2/release/?fmt=json&limit=1&query=" + URLEncoder.encode(term, "UTF-8");
            String json = httpGet(url); if (json == null) return null;
            org.json.JSONArray rel = new org.json.JSONObject(json).optJSONArray("releases");
            if (rel == null || rel.length() == 0) return null;
            String mbid = rel.getJSONObject(0).optString("id", "");
            if (mbid.length() == 0) return null;
            String size = optCalidad.equals("normal") ? "250" : "500";
            return httpGetBytes("https://coverartarchive.org/release/" + mbid + "/front-" + size);
        } catch (Exception e) { return null; }
    }
    private HttpURLConnection abrirSiguiendo(String u) throws Exception {
        String cur = u;
        for (int i = 0; i < 5; i++) {
            HttpURLConnection c = abrir(cur);
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.length() == 0) return abrir(cur);
                if (loc.startsWith("/")) { URL b = new URL(cur); loc = b.getProtocol() + "://" + b.getHost() + loc; }
                cur = loc;
                continue;
            }
            return c;
        }
        return abrir(cur);
    }
    private String ultimoError = "";
    private String httpGet(String u) {
        try {
            HttpURLConnection c = abrirSiguiendo(u);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close(); c.disconnect();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) { ultimoError = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : ""); return null; }
    }
    private byte[] httpGetBytes(String u) {
        try {
            HttpURLConnection c = abrirSiguiendo(u);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close(); c.disconnect();
            return bo.toByteArray();
        } catch (Exception e) { return null; }
    }
    private HttpURLConnection abrir(String u) throws Exception {
        URL url = new URL(u);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(9000); c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.2.2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/40 Mobile Safari/537.36");
        c.setRequestProperty("Accept", "*/*");
        if (c instanceof HttpsURLConnection) {
            if (conscryptOk && conscryptFactory != null) {
                // Conscrypt cargó: usar su TLS moderno (como Poweramp)
                try { ((HttpsURLConnection) c).setSSLSocketFactory(conscryptFactory); } catch (Exception e) {}
            } else if (Build.VERSION.SDK_INT < 21) {
                // Respaldo: si Conscrypt no cargó, intentar con el candado del sistema
                try { ((HttpsURLConnection) c).setSSLSocketFactory(new Tls12SocketFactory()); } catch (Exception e) {}
            }
        }
        return c;
    }

    // ---------- Escribir carátula dentro del MP3 (ID3v2.3) ----------
    private boolean embedArt(Song s, byte[] img) {
        try {
            if (!s.path.toLowerCase(Locale.US).endsWith(".mp3")) return false;
            File f = new File(s.path);
            // Averiguar el tamaño del tag ID3 viejo leyendo SOLO los primeros 10 bytes (no todo el archivo)
            int start = 0;
            FileInputStream head = new FileInputStream(f);
            byte[] h = new byte[10];
            int leidos = head.read(h);
            head.close();
            if (leidos == 10 && (h[0] & 0xff) == 0x49 && (h[1] & 0xff) == 0x44 && (h[2] & 0xff) == 0x33) {
                start = 10 + ((h[6] & 127) * 2097152 + (h[7] & 127) * 16384 + (h[8] & 127) * 128 + (h[9] & 127));
            }
            byte[] tag = construirTag(s, img);
            // Escribir a un archivo temporal por PEDAZOS (streaming), sin cargar el MP3 completo en memoria
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            FileInputStream in = new FileInputStream(f);
            long porSaltar = start;
            while (porSaltar > 0) { long sk = in.skip(porSaltar); if (sk <= 0) break; porSaltar -= sk; }
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(tag);
            byte[] chunk = new byte[65536];  // 64 KB por vuelta
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
            in.close(); out.flush(); out.close();
            // Reemplazar el original por el temporal
            if (f.delete() && tmp.renameTo(f)) return true;
            // Si el rename falla, intentar copiar de vuelta
            tmp.delete();
            return false;
        } catch (Throwable t) { return false; }
    }
    private byte[] leerArchivo(File f) throws Exception {
        InputStream in = new java.io.FileInputStream(f);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[16384]; int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        return bo.toByteArray();
    }
    private byte[] construirTag(Song s, byte[] img) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (s.title != null) body.write(frameTexto("TIT2", s.title));
        if (s.artist != null && s.artist.length() > 0) body.write(frameTexto("TPE1", s.artist));
        if (s.album != null && s.album.length() > 0) body.write(frameTexto("TALB", s.album));
        if (img != null) body.write(frameApic(img));
        byte[] b = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{ 0x49, 0x44, 0x33, 3, 0, 0 }); // "ID3" v2.3
        out.write(new byte[]{ (byte)((b.length >> 21) & 127), (byte)((b.length >> 14) & 127), (byte)((b.length >> 7) & 127), (byte)(b.length & 127) });
        out.write(b);
        return out.toByteArray();
    }
    private byte[] frameTexto(String id, String txt) throws Exception {
        byte[] t = txt.getBytes("UTF-8");
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(3); d.write(t); // encoding UTF-8
        return frame(id, d.toByteArray());
    }
    private byte[] frameApic(byte[] img) throws Exception {
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(0); // encoding latin1
        d.write("image/jpeg".getBytes("ISO-8859-1")); d.write(0); // mime + null
        d.write(3); // tipo: portada frontal
        d.write(0); // descripción vacía + null
        d.write(img);
        return frame("APIC", d.toByteArray());
    }
    private byte[] frame(String id, byte[] data) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(id.getBytes("ISO-8859-1"));
        int L = data.length;
        o.write(new byte[]{ (byte)((L >> 24) & 255), (byte)((L >> 16) & 255), (byte)((L >> 8) & 255), (byte)(L & 255) });
        o.write(new byte[]{ 0, 0 });
        o.write(data);
        return o.toByteArray();
    }

    private void aplicarEfectos() {
        boolean sonando = (mp != null && prepared && mp.isPlaying());
        boolean anillos = sonando && (efectoModo == 0 || efectoModo == 3);
        boolean parts   = sonando && (efectoModo == 1 || efectoModo == 3);
        boolean brillo  = sonando && (efectoModo == 2 || efectoModo == 3);
        try { if (vizBg != null) { if (anillos) vizBg.iniciar(); else vizBg.parar(); } } catch (Exception e) {}
        try { if (particles != null) { particles.setParts(parts); particles.setBrillo(brillo); if (parts || brillo) particles.iniciar(); else particles.parar(); } } catch (Exception e) {}
        // Efecto "Nombre + ecualizador" (modo 5) y "Disco girando" (modo 6, tambien muestra el nombre+ecualizador al lado)
        boolean eqOn = (efectoModo == 5 || efectoModo == 6);
        try {
            // en disco y letras se oculta la caratula nitida (queda el fondo borroso, como en PC)
            if (imgArt != null) imgArt.setVisibility((efectoModo == 6 || efectoModo == 7) ? View.INVISIBLE : View.VISIBLE);
        } catch (Exception e) {}
        try {
            if (eqNombre != null) {
                if (eqOn) {
                    Song s = cancionActual();
                    if (s != null) eqNombre.setInfo(s.artist != null && s.artist.length() > 0 ? s.artist : "", s.title);
                }
                eqNombre.setSonando(sonando);
                eqNombre.setActivo(eqOn);
            }
        } catch (Exception e) {}
        try {
            boolean discoOn = (efectoModo == 6);
            if (discoImg != null) {
                if (discoOn) {
                    rearmarDisco();
                    discoImg.setVisibility(View.VISIBLE);
                    iniciarGiroDisco(sonando);
                } else {
                    pararGiroDisco();
                    discoImg.setVisibility(View.GONE);
                }
            }
            if (discoView != null) discoView.setActivo(false);   // ya no se usa la vista vieja
        } catch (Exception e) {}
        try {
            // Efecto Letras (modo 7)
            boolean letrasOn = (efectoModo == 7);
            if (letrasTexto != null) letrasTexto.setVisibility(letrasOn ? View.VISIBLE : View.GONE);
            if (letrasDim != null) letrasDim.setVisibility(letrasOn ? View.VISIBLE : View.GONE);
            if (letraCtrl != null) letraCtrl.setVisibility(letrasOn ? View.VISIBLE : View.GONE);
            if (!letrasOn && letrasAviso != null) letrasAviso.setVisibility(View.GONE);
            if (letrasOn) {
                Song s = cancionActual();
                if (s != null && (letraSongPath == null || !letraSongPath.equals(s.path))) cargarLetrasDe(s);
            }
        } catch (Exception e) {}
    }
    // ===== DISCO GIRANDO (ImageView + animacion, confiable en Android viejo) =====
    private android.graphics.Bitmap obtenerDiscoBitmap(android.graphics.Bitmap cover, int sizePedido){
        int size = (sizePedido >= 120) ? sizePedido : 440;
        String key = size + "|" + ((cover != null && !cover.isRecycled()) ? ("c" + cover.getWidth() + "x" + cover.getHeight() + "@" + System.identityHashCode(cover)) : "generico");
        if (discoBmpCache != null && key.equals(discoCacheKey)) return discoBmpCache;
        try {
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas cv = new android.graphics.Canvas(bmp);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            float cx = size/2f, cy = size/2f, r = size * 0.455f;   // margen para la sombra (flota como PC)
            // ===== SOMBRA suave alrededor: CENTRADA y simetrica (a prueba de giro, sin cortes) =====
            android.graphics.RadialGradient somb = new android.graphics.RadialGradient(cx, cy, r*1.07f,
                new int[]{0x4D000000, 0x4D000000, 0x00000000}, new float[]{0f, 0.90f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setStyle(android.graphics.Paint.Style.FILL); p.setShader(somb);
            cv.drawCircle(cx, cy, r*1.07f, p); p.setShader(null);
            // ===== VINILO =====
            p.setColor(0xFF050505);
            cv.drawCircle(cx, cy, r, p);
            android.graphics.RadialGradient rg = new android.graphics.RadialGradient(cx, cy, r,
                new int[]{0xFF262626, 0xFF0C0C0C, 0xFF060606}, new float[]{0f, 0.34f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setShader(rg); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            // surcos finos
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(1f); p.setColor(0x15FFFFFF);
            for (float rr = r; rr > r*0.13f; rr -= 3f) cv.drawCircle(cx, cy, rr, p);
            // LUZ DIFUSA desde arriba-izquierda (suave y gradual, como PC; sin parches)
            android.graphics.RadialGradient luz = new android.graphics.RadialGradient(cx - r*0.75f, cy - r*0.75f, r*2.3f,
                new int[]{0x34FFFFFF, 0x00FFFFFF}, new float[]{0f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setStyle(android.graphics.Paint.Style.FILL); p.setShader(luz); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            // saten diagonal suave
            android.graphics.LinearGradient sheen = new android.graphics.LinearGradient(cx-r, cy-r, cx+r, cy+r,
                new int[]{0x20FFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x12FFFFFF}, new float[]{0f, 0.35f, 0.68f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setShader(sheen); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            // MANCHAS suaves de luz blanca sobre el vinilo (como el PC: satinado natural)
            android.graphics.RadialGradient m1 = new android.graphics.RadialGradient(cx + r*0.45f, cy - r*0.05f, r*0.38f,
                new int[]{0x16FFFFFF, 0x00FFFFFF}, new float[]{0f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setStyle(android.graphics.Paint.Style.FILL); p.setShader(m1); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            android.graphics.RadialGradient m2 = new android.graphics.RadialGradient(cx - r*0.05f, cy + r*0.55f, r*0.36f,
                new int[]{0x12FFFFFF, 0x00FFFFFF}, new float[]{0f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setShader(m2); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            // vignette del borde (profundidad)
            android.graphics.RadialGradient vg = new android.graphics.RadialGradient(cx, cy, r,
                new int[]{0x00000000, 0x00000000, 0x6E000000}, new float[]{0f, 0.82f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            p.setShader(vg); cv.drawCircle(cx, cy, r, p); p.setShader(null);
            // borde interno sutil
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(1.5f); p.setColor(0x14FFFFFF);
            cv.drawCircle(cx, cy, r-1, p);
            // ===== ETIQUETA =====
            float lr = r*0.40f;
            // sombrita de la etiqueta (como PC)
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(0x5A000000);
            cv.drawCircle(cx, cy + size*0.006f, lr + size*0.012f, p);
            if (cover != null && !cover.isRecycled()){
                android.graphics.Path path = new android.graphics.Path(); path.addCircle(cx, cy, lr, android.graphics.Path.Direction.CW);
                cv.save(); cv.clipPath(path);
                android.graphics.Rect src = new android.graphics.Rect(0,0,cover.getWidth(),cover.getHeight());
                android.graphics.RectF dst = new android.graphics.RectF(cx-lr, cy-lr, cx+lr, cy+lr);
                p.setStyle(android.graphics.Paint.Style.FILL);
                p.setColor(0xFFFFFFFF);   // IMPORTANTE: pincel a alpha LLENO (la caratula sale nitida, no fantasma)
                p.setFilterBitmap(true);
                cv.drawBitmap(cover, src, dst, p);
                cv.restore();
            } else {
                p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(accent);
                cv.drawCircle(cx, cy, lr, p);
                p.setColor(0xFF111111); p.setTextAlign(android.graphics.Paint.Align.CENTER);
                p.setTextSize(lr*0.5f); p.setFakeBoldText(true);
                cv.drawText("JFV", cx, cy + lr*0.18f, p);
                p.setFakeBoldText(false); p.setTextAlign(android.graphics.Paint.Align.LEFT);
            }
            // aro oscuro MARCADO (como PC) + aro blanco fino
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(size*0.012f); p.setColor(0xBE000000);
            cv.drawCircle(cx, cy, lr + size*0.006f, p);
            p.setStrokeWidth(size*0.004f); p.setColor(0x37FFFFFF);
            cv.drawCircle(cx, cy, lr, p);
            // hueco central
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(0xFF0C0C0C);
            cv.drawCircle(cx, cy, size*0.013f, p);
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(2f); p.setColor(0x50FFFFFF);
            cv.drawCircle(cx, cy, size*0.013f, p);
            discoBmpCache = bmp; discoCacheKey = key;
            return bmp;
        } catch (Throwable t) { return null; }
    }
    private void rearmarDisco(){
        if (discoImg == null) return;
        int vw = discoImg.getWidth(), vh = discoImg.getHeight();
        int size = Math.min(vw, vh);
        if (size < 120) {
            // la vista aun no tiene tamano: armar provisional y rearmar al medirse (evita el moire por escalado)
            android.graphics.Bitmap tmp = obtenerDiscoBitmap(portadaActualBmp, 440);
            if (tmp != null) discoImg.setImageBitmap(tmp);
            discoImg.post(new Runnable(){ public void run(){
                try {
                    int w2 = discoImg.getWidth(), h2 = discoImg.getHeight();
                    int s2 = Math.min(w2, h2);
                    if (s2 >= 120 && efectoModo == 6) {
                        discoBmpCache = null; discoCacheKey = null;
                        android.graphics.Bitmap nb = obtenerDiscoBitmap(portadaActualBmp, s2);
                        if (nb != null) discoImg.setImageBitmap(nb);
                    }
                } catch (Exception e) {}
            }});
            return;
        }
        android.graphics.Bitmap bmp = obtenerDiscoBitmap(portadaActualBmp, size);
        if (bmp != null) discoImg.setImageBitmap(bmp);
    }
    private final Runnable giroRunnable = new Runnable(){ public void run(){
        if (discoImg != null && discoAnimando) {
            anguloDisco += 3.0f; if (anguloDisco >= 360f) anguloDisco -= 360f;
            try { discoImg.setRotation(anguloDisco); } catch (Exception e) {}
            handler.postDelayed(this, 33);
        }
    }};
    private void iniciarGiroDisco(boolean sonando){
        if (discoImg == null) return;
        if (sonando) {
            if (!discoAnimando){ discoAnimando = true; handler.post(giroRunnable); }
        } else {
            // EN PAUSA: se detiene JUSTO DONDE VA (sin brincar), como un tocadiscos real
            discoAnimando = false;
        }
    }
    private void pararGiroDisco(){
        discoAnimando = false;
    }
    // ===== LETRAS (karaoke) =====
    private void ajustarLetraOffset(double d){
        letraOffset = Math.round((letraOffset + d) * 10.0) / 10.0;
        if (letraOffLbl != null) letraOffLbl.setText((letraOffset>0?"+":"") + String.format(java.util.Locale.US,"%.1f",letraOffset) + "s");
        letraUltimaIdx = -2;
        guardarOffsetEnUsb();
    }
    private String baseLetra(Song s){
        String n = (s.title != null && s.title.length()>0) ? s.title : (s.path!=null? new java.io.File(s.path).getName() : "song");
        String art = (s.artist != null && !s.artist.equals("Desconocido")) ? s.artist : "";
        String base = (art.length()>0 ? art + " - " : "") + n;
        return base.replaceAll("[\\\\/:*?\"<>|]", " ").replaceAll("\\s+", " ").trim();
    }
    private java.io.File archivoLrc(Song s){
        if (s == null || s.path == null) return null;
        java.io.File f = new java.io.File(s.path);
        java.io.File dir = f.getParentFile();
        if (dir == null) return null;
        String nom = f.getName();
        int p = nom.lastIndexOf('.'); if (p>0) nom = nom.substring(0,p);
        return new java.io.File(dir, nom + ".lrc");
    }
    private double leerOffsetLRC(String txt){
        try { java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[offset:\\s*([+-]?\\d+)\\s*\\]", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(txt);
            if (m.find()) return Integer.parseInt(m.group(1))/1000.0; } catch (Exception e) {}
        return 0;
    }
    private void parseLetra(String txt){
        synchronized (letraLock){
            letraTiempos.clear(); letraLineas.clear(); letraSync=false; letraPlain=null;
            if (txt == null){ return; }
            if (txt.startsWith("PLAIN\n")){ letraPlain = txt.substring(6); return; }
            java.util.regex.Pattern pt = java.util.regex.Pattern.compile("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\]");
            String[] ls = txt.split("\\r?\\n");
            java.util.ArrayList<long[]> tmp = new java.util.ArrayList<long[]>();
            java.util.ArrayList<String> tmpTxt = new java.util.ArrayList<String>();
            for (String l : ls){
                java.util.regex.Matcher m = pt.matcher(l);
                java.util.ArrayList<Long> ts = new java.util.ArrayList<Long>();
                while (m.find()){ long mm = Long.parseLong(m.group(1)); double ss = Double.parseDouble(m.group(2)); ts.add((long)((mm*60+ss)*1000)); }
                String texto = l.replaceAll("\\[[^\\]]*\\]", "").trim();
                for (Long tt : ts){ tmp.add(new long[]{tt}); tmpTxt.add(texto); }
            }
            // ordenar por tiempo
            Integer[] idx = new Integer[tmp.size()];
            for (int i=0;i<idx.length;i++) idx[i]=i;
            final java.util.ArrayList<long[]> ftmp = tmp;
            java.util.Arrays.sort(idx, new java.util.Comparator<Integer>(){ public int compare(Integer a, Integer b){ return Long.valueOf(ftmp.get(a)[0]).compareTo(ftmp.get(b)[0]); } });
            for (int i=0;i<idx.length;i++){ letraTiempos.add(tmp.get(idx[i])[0]); letraLineas.add(tmpTxt.get(idx[i])); }
            letraSync = letraTiempos.size() > 0;
            if (!letraSync) letraPlain = txt;
        }
    }
    private void mostrarAvisoLetra(final String msg){
        runOnUiThread(new Runnable(){ public void run(){
            if (letrasAviso == null) return;
            if (msg == null || msg.length()==0){ letrasAviso.setVisibility(View.GONE); }
            else { letrasAviso.setText(msg); letrasAviso.setVisibility(View.VISIBLE); }
        }});
    }
    private void cargarLetrasDe(final Song s){
        if (s == null) return;
        letraSongPath = s.path;
        synchronized (letraLock){ letraTiempos.clear(); letraLineas.clear(); letraSync=false; letraPlain=null; }
        letraOffset = 0; letraUltimaIdx = -2;
        if (letrasTexto != null) letrasTexto.setText("Buscando letra...");
        mostrarAvisoLetra("");
        new Thread(new Runnable(){ public void run(){
            String txt = null;
            // 1) archivo .lrc en el USB (offline)
            try { java.io.File lf = archivoLrc(s);
                if (lf != null && lf.exists()){ txt = leerArchivoTexto(lf); }
            } catch (Exception e) {}
            // 2) bajar de internet
            if (txt == null){
                if (!hayInternet()){ ponerTextoLetra("Sin conexion a internet"); return; }
                ponerTextoLetra("Bajando letra...");
                txt = bajarLetra(s);
                if (txt != null && !txt.startsWith("PLAIN\n")){ try { java.io.File lf=archivoLrc(s); if(lf!=null) escribirArchivoTexto(lf, txt); } catch (Exception e) {} }
            }
            if (txt == null){ ponerTextoLetra(hayInternet()? "Sin letra sincronizada" : "Sin conexion a internet"); return; }
            final double off = leerOffsetLRC(txt);
            parseLetra(txt);
            final boolean sync = letraSync;
            runOnUiThread(new Runnable(){ public void run(){
                if (sync){
                    letraOffset = off;
                    if (letraOffLbl != null) letraOffLbl.setText((letraOffset>0?"+":"") + String.format(java.util.Locale.US,"%.1f",letraOffset) + "s");
                    mostrarAvisoLetra("");
                    if (letrasTexto != null) letrasTexto.setText("");
                    letraUltimaIdx = -2;
                    try { actualizarLetraLinea(); } catch (Exception e) {}
                    // FORZAR refresco en tiempo real: reintentar unas veces por si el momento no coincidio
                    handler.postDelayed(new Runnable(){ public void run(){ letraUltimaIdx = -2; try { actualizarLetraLinea(); } catch (Exception e) {} }}, 150);
                    handler.postDelayed(new Runnable(){ public void run(){ letraUltimaIdx = -2; try { actualizarLetraLinea(); } catch (Exception e) {} }}, 500);
                    handler.postDelayed(new Runnable(){ public void run(){ try { actualizarLetraLinea(); } catch (Exception e) {} }}, 1000);
                    try { handler.removeCallbacks(actualizador); handler.post(actualizador); } catch (Exception e) {}   // asegurar que el actualizador corra
                } else {
                    synchronized (letraLock){ letraTiempos.clear(); letraLineas.clear(); letraPlain=null; letraSync=false; }
                    if (letrasTexto != null) letrasTexto.setText("Sin letra sincronizada");
                    mostrarAvisoLetra("");
                }
            }});
        }}).start();
    }
    private void ponerTextoLetra(final String m){
        runOnUiThread(new Runnable(){ public void run(){ if (letrasTexto != null) letrasTexto.setText(m); }});
    }
    private String enc(String s){ try { return java.net.URLEncoder.encode(s==null?"":s,"UTF-8"); } catch (Exception e) { return ""; } }
    private String limpiarParaLetra(String s){
        if (s == null) return "";
        s = s.replaceAll("\\([^)]*\\)", " ").replaceAll("\\[[^\\]]*\\]", " ");
        s = s.replaceAll("(?i)\\b(feat|ft|featuring)\\b.*", " ");
        s = s.replaceAll("(?i)\\b(remix|remastered|remaster|official|video|audio|lyrics|letra|hd|hq|4k|en vivo|live|version)\\b", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }
    // devuelve la PRIMERA syncedLyrics NO nula (sirve para /get y /search)
    private String syncedDeJson(String json){
        if (json == null) return null;
        int from = 0; String key = "\"syncedLyrics\":";
        while (true){
            int p = json.indexOf(key, from); if (p < 0) return null;
            int i = p + key.length();
            while (i < json.length() && (json.charAt(i)==' '||json.charAt(i)=='\n'||json.charAt(i)=='\r'||json.charAt(i)=='\t')) i++;
            if (i < json.length() && json.charAt(i) == '"'){
                i++; StringBuilder sb = new StringBuilder();
                while (i < json.length()){ char c = json.charAt(i);
                    if (c == '\\' && i+1 < json.length()){ sb.append(c); sb.append(json.charAt(i+1)); i+=2; continue; }
                    if (c == '"') break; sb.append(c); i++;
                }
                String val = sb.toString();
                if (val.length() > 0) return desescapar(val);
            }
            from = p + key.length();
        }
    }
    private String getSync(String art, String son, int dur){
        try { String u = "https://lrclib.net/api/get?artist_name=" + enc(art) + "&track_name=" + enc(son);
            if (dur > 0) u += "&duration=" + dur;
            return syncedDeJson(httpGet(u));
        } catch (Exception e) { return null; }
    }
    private String searchSync(String q){
        try { return syncedDeJson(httpGet("https://lrclib.net/api/search?q=" + enc(q))); } catch (Exception e) { return null; }
    }
    private String bajarLetra(Song s){
        try {
            String art = (s.artist != null && !s.artist.equals("Desconocido")) ? s.artist : "";
            String son = (s.title != null && s.title.length()>0) ? s.title : (s.path!=null? new java.io.File(s.path).getName().replaceAll("\\.[a-zA-Z0-9]{2,4}$","") : "");
            int dur = 0; try { if (mp != null && prepared) dur = mp.getDuration()/1000; } catch (Exception e) {}
            String artL = limpiarParaLetra(art), sonL = limpiarParaLetra(son);
            String r;
            r = getSync(art, son, dur); if (r != null) return r;
            if (dur > 0){ r = getSync(art, son, 0); if (r != null) return r; }
            if (!artL.equals(art) || !sonL.equals(son)){ r = getSync(artL, sonL, 0); if (r != null) return r; }
            r = searchSync((art + " " + son).trim()); if (r != null) return r;
            r = searchSync((artL + " " + sonL).trim()); if (r != null) return r;
            r = searchSync(sonL.length()>0 ? sonL : son); if (r != null) return r;
        } catch (Exception e) {}
        return null;   // SOLO sincronizadas: si no hay, null
    }
    private String extraerJson(String json, String campo){
        try {
            String key = "\"" + campo + "\":";
            int p = json.indexOf(key); if (p < 0) return null;
            int i = p + key.length();
            while (i < json.length() && (json.charAt(i)==' '||json.charAt(i)=='\n'||json.charAt(i)=='\r')) i++;
            if (i >= json.length() || json.charAt(i) != '"') return null;
            i++; StringBuilder sb = new StringBuilder();
            while (i < json.length()){ char c = json.charAt(i);
                if (c == '\\' && i+1 < json.length()){ sb.append(c); sb.append(json.charAt(i+1)); i+=2; continue; }
                if (c == '"') break;
                sb.append(c); i++;
            }
            return sb.toString();
        } catch (Exception e) { return null; }
    }
    private String desescapar(String s){
        if (s == null) return null;
        return s.replace("\\n","\n").replace("\\r","").replace("\\\"","\"").replace("\\/","/").replace("\\\\","\\");
    }
    private void guardarOffsetEnUsb(){
        final Song s = cancionActual();
        new Thread(new Runnable(){ public void run(){
            try {
                java.io.File lf = archivoLrc(s); if (lf == null || !lf.exists()) return;
                String cuerpo = leerArchivoTexto(lf);
                if (cuerpo == null) return;
                cuerpo = cuerpo.replaceAll("(?i)^\\s*\\[offset:[^\\]]*\\]\\s*\\r?\\n?", "");
                int ms = (int)Math.round(letraOffset*1000);
                String nuevo = "[offset:" + (ms>=0?"+":"") + ms + "]\n" + cuerpo;
                escribirArchivoTexto(lf, nuevo);
            } catch (Exception e) {}
        }}).start();
    }
    private String leerArchivoTexto(java.io.File f){
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) { return null; }
    }
    private void escribirArchivoTexto(java.io.File f, String txt){
        try {
            java.io.FileOutputStream o = new java.io.FileOutputStream(f);
            o.write(txt.getBytes("UTF-8")); o.close();
        } catch (Exception e) {}
    }
    private void actualizarLetraLinea(){
        if (efectoModo != 7 || letrasTexto == null) return;
        int pos = 0; try { if (mp != null && prepared) pos = mp.getCurrentPosition(); } catch (Exception e) {}
        String linea = ""; int cur = -1;
        synchronized (letraLock){
            if (letraSync && letraTiempos.size() > 0){
                long t = (long)(pos + letraOffset*1000 + 200);
                for (int k=0;k<letraTiempos.size();k++){ if (letraTiempos.get(k) <= t) cur = k; else break; }
                if (cur >= 0 && cur < letraLineas.size()) linea = letraLineas.get(cur);
            } else if (letraPlain != null){
                String[] ls = letraPlain.split("\\n");
                java.util.ArrayList<String> vis = new java.util.ArrayList<String>();
                for (String x : ls){ if (x.trim().length()>0) vis.add(x); }
                if (vis.size() > 0){
                    int dur = 200000; try { if (mp!=null&&prepared) dur = mp.getDuration(); } catch (Exception e) {}
                    if (dur <= 0) dur = 200000;
                    double p2 = (pos + letraOffset*1000) / (double)dur;
                    cur = (int)Math.floor(p2 * vis.size());
                    if (cur < 0) cur = 0; if (cur >= vis.size()) cur = vis.size()-1;
                    linea = vis.get(cur);
                }
            }
        }
        if (cur == letraUltimaIdx) return;
        letraUltimaIdx = cur;
        final String fl = linea.toUpperCase();
        runOnUiThread(new Runnable(){ public void run(){ if (letrasTexto != null) { letrasTexto.setText(fl); animarLetra(); } }});
    }
    private void animarLetra(){
        if (letrasTexto == null) return;
        try {
            android.view.animation.AnimationSet set = new android.view.animation.AnimationSet(true);
            android.view.animation.AlphaAnimation fade = new android.view.animation.AlphaAnimation(0f, 1f);
            android.view.animation.TranslateAnimation slide = new android.view.animation.TranslateAnimation(0, 0, 20f, 0);
            set.addAnimation(fade); set.addAnimation(slide);
            set.setDuration(340);
            set.setInterpolator(new android.view.animation.DecelerateInterpolator());
            letrasTexto.startAnimation(set);
        } catch (Exception e) {}
    }
    // ===== ANALIZADOR DE 16 BITS (ecualizador natural). Si falla, vuelve solo al Visualizer =====
    private AnalizadorAudio analizador = null;
    private void detenerAnalizador() {
        try { if (analizador != null) analizador.detener(); } catch (Throwable e) {}
        analizador = null;
        try { if (eqNombre != null) eqNombre.setExterno(false); } catch (Throwable e) {}
    }
    private String eqEstado = "";
    private boolean eqAvisado = false;
    private void ponerEstadoEq(String s, boolean aviso) {
        eqEstado = s;
        try { TextView tv = (TextView) findViewById(R.id.txtEqEstado); if (tv != null) tv.setText(s); } catch (Throwable e) {}
        if (aviso) { try { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); } catch (Throwable e) {} }
    }
    private void iniciarAnalizador(String path) {
        detenerAnalizador();
        if (!optEqFino) { ponerEstadoEq("Apagado: usando el ecualizador básico", false); return; }
        if (path == null || mp == null) return;
        try {
            final AnalizadorAudio[] ref = new AnalizadorAudio[1];
            final AnalizadorAudio an = new AnalizadorAudio(path, mp, new AnalizadorAudio.Oyente() {
                public void niveles(float[] b) { if (eqNombre != null) eqNombre.setNiveles(b); }
                public void fallo() { runOnUiThread(new Runnable() { public void run() {
                    analizador = null;
                    try { eqNombre.setExterno(false); } catch (Throwable e) {}
                    String m = (ref[0] != null) ? ref[0].motivo : "";
                    ponerEstadoEq("FALLÓ, usando el básico: " + m, true);
                } }); }
            });
            ref[0] = an;
            if (an.iniciar()) {
                analizador = an; eqNombre.setExterno(true);
                ponerEstadoEq("Arrancando...", false);
                // a los 3 segundos confirmar que de verdad llegan datos de audio
                handler.postDelayed(new Runnable() { public void run() {
                    if (analizador != an) return;
                    if (an.cuadros > 20) ponerEstadoEq("ACTIVO: barras de 16 bits (" + an.cuadros + " análisis)", !eqAvisado);
                    else { ponerEstadoEq("No llegan datos (" + an.cuadros + "), usando el básico. " + an.motivo, true); detenerAnalizador(); }
                    eqAvisado = true;
                } }, 3000);
            } else {
                ponerEstadoEq("No disponible, usando el básico: " + an.motivo, !eqAvisado);
                eqAvisado = true;
            }
        } catch (Throwable e) { analizador = null; try { eqNombre.setExterno(false); } catch (Throwable e2) {} ponerEstadoEq("No disponible: " + e, true); }
    }
    private void attachVisualizer() {
        try {
            if (visualizer != null) {
                try { visualizer.setEnabled(false); } catch (Exception e) {}
                try { visualizer.release(); } catch (Exception e) {}
                visualizer = null;
            }
            if (mp == null) return;
            visualizer = new Visualizer(mp.getAudioSessionId());
            int[] rango = Visualizer.getCaptureSizeRange();
            int cap = 128; if (cap < rango[0]) cap = rango[0]; if (cap > rango[1]) cap = rango[1];   // 64 bandas, igual que el PC (fftSize 128)
            visualizer.setCaptureSize(cap);
            int rate = (Visualizer.getMaxCaptureRate() * 3) / 4;
            visualizer.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                public void onWaveFormDataCapture(Visualizer v, byte[] wave, int r) {}
                public void onFftDataCapture(Visualizer v, byte[] data, int r) { if (vizBg != null) vizBg.setFft(data); if (particles != null) particles.setFft(data); if (eqNombre != null) eqNombre.setFft(data); }
            }, rate, false, true);
            visualizer.setEnabled(true);
        } catch (Throwable t) { visualizer = null; }
    }

    private void aplicarTema() {
        if (optTema.equals("azul")) accent = 0xFF3B82F6;
        else if (optTema.equals("rojo")) accent = 0xFFEF4444;
        else if (optTema.equals("verde")) accent = 0xFF22C55E;
        else accent = 0xFFFFB020;
        try { ((Button) findViewById(R.id.btnEq)).setTextColor(0xFFFFFFFF); } catch (Exception e) {}
        try { if (eqNombre != null) eqNombre.setColor(accent); } catch (Exception e) {}   // barras y cancion en el color del tema (como PC)
        try { pintarFav(); } catch (Exception e) {}
        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
        try { pintarSegCalidad(); pintarSegOrden(); } catch (Exception e) {}
        try { if (vizBg != null) vizBg.setColor(accent); } catch (Exception e) {}
        try { if (particles != null) particles.setColor(accent); } catch (Exception e) {}
        // la version que sale en Ajustes, en el color del tema
        try { pintarBotonControl(); } catch (Exception e) {}
        try { TextView tv = (TextView) findViewById(R.id.txtVersionAj); tv.setText(VERSION_RADIO); tv.setTextColor(accent); tv.setTypeface(null, android.graphics.Typeface.BOLD); } catch (Exception e) {}
    }
    private void pintarSegCalidad() {
        int[] ids = { R.id.calNormal, R.id.calAlta, R.id.calMaxima };
        String[] vals = { "normal", "alta", "maxima" };
        for (int i = 0; i < ids.length; i++) { Button b = (Button) findViewById(ids[i]); boolean on = vals[i].equals(optCalidad); b.setBackgroundColor(on ? accent : 0xFF1C1C26); b.setTextColor(on ? 0xFF0A0A0E : 0xFF8B8B9A); }
    }
    private void pintarSegOrden() {
        int[] ids = { R.id.ordNombre, R.id.ordArtista, R.id.ordFecha };
        String[] vals = { "nombre", "artista", "fecha" };
        for (int i = 0; i < ids.length; i++) { Button b = (Button) findViewById(ids[i]); boolean on = vals[i].equals(optOrden); b.setBackgroundColor(on ? accent : 0xFF1C1C26); b.setTextColor(on ? 0xFF0A0A0E : 0xFF8B8B9A); }
    }
    private void ordenarSongs(ArrayList<Song> arr) {
        Collections.sort(arr, new Comparator<Song>() {
            public int compare(Song a, Song b) {
                if (optOrden.equals("artista")) return (a.artist == null ? "" : a.artist).compareToIgnoreCase(b.artist == null ? "" : b.artist);
                if (optOrden.equals("fecha")) return (b.fecha < a.fecha) ? -1 : (b.fecha > a.fecha ? 1 : 0);
                return (a.title == null ? "" : a.title).compareToIgnoreCase(b.title == null ? "" : b.title);
            }
        });
    }
    private void reordenar() {
        for (Carpeta c : carpetas) ordenarSongs(c.songs);
        adapter.notifyDataSetChanged();
    }

    private void aplicarPantalla() {
        if (optPantalla) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            liberarWake();
        }
    }
    private void tomarWake() {
        if (!optPantalla) return;
        try {
            if (wakeCpu == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                wakeCpu = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SonidoJFV:play");
            }
            if (!wakeCpu.isHeld()) wakeCpu.acquire();
        } catch (Exception e) {}
    }
    private void liberarWake() { try { if (wakeCpu != null && wakeCpu.isHeld()) wakeCpu.release(); } catch (Exception e) {} }

    private void registrarUsbReceiver() {
        try {
            usbReceiver = new android.content.BroadcastReceiver() {
                public void onReceive(Context c, android.content.Intent i) {
                    String a = i.getAction();
                    if (a == null) return;
                    if (a.equals(android.content.Intent.ACTION_MEDIA_MOUNTED)) {
                        // USB CONECTADO: enfocar en el USB (ignora la interna) si la opción está encendida
                        if (optAutoDetectar) {
                            Toast.makeText(MainActivity.this, "USB detectado, enfocando…", Toast.LENGTH_SHORT).show();
                            handler.postDelayed(new Runnable(){ public void run(){ detectarYEnfocarUsb(); } }, 1800);
                        }
                    } else {
                        // USB DESCONECTADO: cortar si está sonando y reescanear para quitar lo que ya no está
                        if (optPausaUsb && mp != null) {
                            try { mp.stop(); } catch (Exception e) {}
                            prepared = false; pintarPlay(false);
                        }
                        handler.postDelayed(new Runnable(){ public void run(){ escanearMusica(); } }, 800);
                    }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(android.content.Intent.ACTION_MEDIA_MOUNTED);
            f.addAction(android.content.Intent.ACTION_MEDIA_EJECT);
            f.addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED);
            f.addAction(android.content.Intent.ACTION_MEDIA_REMOVED);
            f.addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL);
            f.addAction(android.content.Intent.ACTION_MEDIA_CHECKING);
            f.addDataScheme("file");
            registerReceiver(usbReceiver, f);
            // Segundo receptor sin scheme (algunos radios no mandan el "file")
            android.content.IntentFilter f2 = new android.content.IntentFilter();
            f2.addAction(android.content.Intent.ACTION_MEDIA_MOUNTED);
            f2.addAction(android.content.Intent.ACTION_MEDIA_EJECT);
            f2.addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED);
            f2.addAction(android.content.Intent.ACTION_MEDIA_REMOVED);
            f2.addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL);
            registerReceiver(usbReceiver, f2);
        } catch (Exception e) {}
    }

    private void registrarNetReceiver() {
        try {
            netReceiver = new android.content.BroadcastReceiver() {
                public void onReceive(Context c, android.content.Intent i) {
                    if (optAuto && !descargaEnCurso && hayInternet() && !carpetas.isEmpty()) descargarFaltantes();
                }
            };
            registerReceiver(netReceiver, new android.content.IntentFilter(android.net.ConnectivityManager.CONNECTIVITY_ACTION));
        } catch (Exception e) {}
    }

    // Cambiar carátula manual (tocando la carátula): buscar y elegir
    // ---- Reproductor de video ----
    private android.widget.VideoView videoView;
    private void abrirVideo(int position) {
        if (position < 0 || position >= videos.size()) return;
        final Song vid = videos.get(position);
        // Cortar la música de verdad (pausar + parar el actualizador + soltar foco de audio)
        try { if (mp != null && prepared) { mp.pause(); } } catch (Exception e) {}
        pintarPlay(false);
        try { handler.removeCallbacks(actualizador); } catch (Exception e) {}
        try { if (am != null) am.abandonAudioFocus(focoListener); } catch (Exception e) {}
        final View pane = findViewById(R.id.paneVideo);
        if (videoView == null) {
            videoView = (android.widget.VideoView) findViewById(R.id.videoView);
            android.widget.MediaController mc = new android.widget.MediaController(this);
            mc.setAnchorView(videoView);
            videoView.setMediaController(mc);
            videoView.setOnPreparedListener(new android.media.MediaPlayer.OnPreparedListener(){
                public void onPrepared(android.media.MediaPlayer m){
                    // Cortar la música JUSTO cuando el video va a empezar (evita que suenen los dos)
                    try { if (mp != null && mp.isPlaying()) mp.pause(); } catch (Exception e) {}
                    try { handler.removeCallbacks(actualizador); } catch (Exception e) {}
                    try { if (am != null) am.abandonAudioFocus(focoListener); } catch (Exception e) {}
                    pintarPlay(false);
                    try { m.start(); } catch (Exception e) {}
                }
            });
            videoView.setOnErrorListener(new android.media.MediaPlayer.OnErrorListener(){
                public boolean onError(android.media.MediaPlayer m, int a, int b){
                    Toast.makeText(MainActivity.this, "Este video no se puede reproducir en el radio (formato no compatible)", Toast.LENGTH_LONG).show();
                    cerrarVideo();
                    return true;
                }
            });
            videoView.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener(){
                public void onCompletion(android.media.MediaPlayer m){ cerrarVideo(); }
            });
        }
        pane.setVisibility(View.VISIBLE);
        try {
            videoView.setVideoPath(vid.path);
            videoView.requestFocus();
            videoView.start();
        } catch (Exception e) {
            Toast.makeText(this, "No se pudo abrir el video", Toast.LENGTH_SHORT).show();
            cerrarVideo();
        }
    }
    private void cerrarVideo() {
        try {
            if (videoView != null) {
                videoView.stopPlayback();                                    // detiene y libera el reproductor de video
                try { videoView.setVideoURI(null); } catch (Exception e) {}  // suelta el archivo por completo
            }
        } catch (Exception e) {}
        videoEstabaReproduciendo = false;   // que la reversa NO lo reviva
        videoPosGuardada = 0;
        View pane = findViewById(R.id.paneVideo);
        if (pane != null) pane.setVisibility(View.GONE);
    }
    // Menú al dejar presionado un video: eliminar del USB
    private void opcionesVideo(final int position) {
        if (position < 0 || position >= videos.size()) return;
        final Song vid = videos.get(position);
        new AlertDialog.Builder(this)
            .setTitle("Eliminar video")
            .setMessage("¿Borrar este video del USB?\n\n" + nombreDe(vid) + "\n\nEsto no se puede deshacer.")
            .setPositiveButton("Eliminar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    boolean borrado = false;
                    try { borrado = new File(vid.path).delete(); } catch (Exception e) {}
                    if (borrado) {
                        videos.remove(position);
                        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                        actualizarHeaderLista();
                        Toast.makeText(MainActivity.this, "Video eliminado", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(MainActivity.this, "No se pudo borrar (¿USB de solo lectura?)", Toast.LENGTH_LONG).show();
                    }
                }
            }).setNegativeButton("Cancelar", null).show();
    }

    // Menú al dejar presionada una canción en una carpeta
    private void opcionesCancion(final int p) {
        if (p < 0 || p >= cancionesCarpeta.size()) return;
        new AlertDialog.Builder(this).setItems(new String[]{ "Corregir nombre y carátula", "Mover a otra carpeta", "Eliminar del USB" },
            new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    if (w == 0) sugerirNombre(cancionesCarpeta.get(p));
                    else if (w == 1) moverCancion(p);
                    else borrarCancion(p);
                }
            }).show();
    }
    // Elegir carpeta destino y mover el archivo
    private void moverCancion(final int p) {
        if (p < 0 || p >= cancionesCarpeta.size()) return;
        final Song s = cancionesCarpeta.get(p);
        final ArrayList<Carpeta> destinos = new ArrayList<Carpeta>();
        for (Carpeta c : carpetas) {
            if (c.esLista || c.path == null) continue;
            if (carpetaAbierta != null && carpetaAbierta.path != null && c.path.equals(carpetaAbierta.path)) continue;
            destinos.add(c);
        }
        if (destinos.isEmpty()) { Toast.makeText(this, "No hay otra carpeta a donde mover", Toast.LENGTH_SHORT).show(); return; }
        String[] nombres = new String[destinos.size()];
        for (int i = 0; i < destinos.size(); i++) nombres[i] = destinos.get(i).name;
        new AlertDialog.Builder(this).setTitle("Mover a…").setItems(nombres, new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) { moverArchivo(s, destinos.get(w)); }
        }).show();
    }
    private void moverArchivo(final Song s, final Carpeta dest) {
        Toast.makeText(this, "Moviendo…", Toast.LENGTH_SHORT).show();
        // Si es la que suena, detenerla para poder mover el archivo
        Song son = cancionActual();
        if (son != null && son.path != null && son.path.equals(s.path)) {
            try { if (mp != null) { mp.stop(); mp.reset(); } } catch (Exception e) {}
            prepared = false; pintarPlay(false);
        }
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try {
                    File orig = new File(s.path);
                    File cd = new File(dest.path); if (!cd.exists()) cd.mkdirs();
                    File nuevo = new File(cd, orig.getName());
                    int n = 1;
                    while (nuevo.exists()) { n++; nuevo = new File(cd, baseNombre(orig.getName()) + "_" + n + extNombre(orig.getName())); }
                    ok = orig.renameTo(nuevo);
                    if (!ok) { if (copiarArchivo(orig, nuevo)) { orig.delete(); ok = true; } }
                    if (ok) s.path = nuevo.getAbsolutePath();
                } catch (Throwable t) { ok = false; }
                final boolean res = ok;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (res) { Toast.makeText(MainActivity.this, "Movida a " + dest.name, Toast.LENGTH_SHORT).show(); escanearMusica(); }
                        else Toast.makeText(MainActivity.this, "No se pudo mover (¿USB de solo lectura?)", Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }
    private boolean copiarArchivo(File a, File b) {
        try {
            FileInputStream in = new FileInputStream(a);
            FileOutputStream out = new FileOutputStream(b);
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close(); out.flush(); out.close(); return true;
        } catch (Throwable t) { return false; }
    }
    private String baseNombre(String n) { int d = n.lastIndexOf('.'); return d > 0 ? n.substring(0, d) : n; }
    private String extNombre(String n) { int d = n.lastIndexOf('.'); return d > 0 ? n.substring(d) : ""; }

    // Borra la canción que está sonando (desde la pantalla principal) y pasa a la siguiente
    // borrar desde el control del celular (sin preguntar aqui: ya pregunto el celular)
    private boolean borrarDesdeCelular(Song s) { return borrarDesdeCelular(s, true); }
    private boolean borrarDesdeCelular(Song s, boolean avisar) {
        if (s == null || s.path == null) return false;
        Song sonando = cancionActual();
        boolean eraLaQueSuena = sonando != null && s.path.equals(sonando.path);
        Song sig = null;
        if (eraLaQueSuena && order.size() > 1) {
            int np = posEnOrden + 1; if (np >= order.size()) np = 0;
            if (np < order.size() && order.get(np) < songs.size()) sig = songs.get(order.get(np));
            if (sig == s) sig = null;
        }
        boolean seguiaSonando = false;
        if (eraLaQueSuena) { try { seguiaSonando = mp != null && prepared && mp.isPlaying(); if (mp != null) { mp.stop(); mp.reset(); } } catch (Exception e) {} prepared = false; pintarPlay(false); }
        boolean borrado = false;
        try { borrado = new File(s.path).delete(); } catch (Exception e) {}
        if (!borrado) return false;
        for (int i = songs.size() - 1; i >= 0; i--) { if (songs.get(i).path != null && songs.get(i).path.equals(s.path)) songs.remove(i); }
        for (int i = cancionesCarpeta.size() - 1; i >= 0; i--) { if (cancionesCarpeta.get(i).path != null && cancionesCarpeta.get(i).path.equals(s.path)) cancionesCarpeta.remove(i); }
        for (int k = 0; k < carpetas.size(); k++) { ArrayList<Song> l = carpetas.get(k).songs; for (int i = l.size() - 1; i >= 0; i--) if (l.get(i).path != null && l.get(i).path.equals(s.path)) l.remove(i); }
        construirOrden();
        if (eraLaQueSuena) {
            if (!songs.isEmpty()) {
                if (sig != null) { int ix = songs.indexOf(sig); posEnOrden = (ix >= 0) ? order.indexOf(ix) : 0; }
                else if (posEnOrden >= order.size()) posEnOrden = 0;
                if (posEnOrden < 0) posEnOrden = 0;
                if (seguiaSonando) cargarYReproducir();
            }
        } else if (sonando != null) { int ix = songs.indexOf(sonando); if (ix >= 0) posEnOrden = order.indexOf(ix); }
        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
        try { actualizarHeaderLista(); } catch (Exception e) {}
        if (avisar) Toast.makeText(this, "Borrada desde el celular: " + nombreDe(s), Toast.LENGTH_SHORT).show();
        return true;
    }
    private void borrarCancionActual() {
        final Song s = cancionActual();
        if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        final String nom = nombreDe(s);
        new AlertDialog.Builder(this)
            .setTitle("Eliminar canción")
            .setMessage("¿Borrar este archivo del USB?\n\n" + nom + "\n\nEsto no se puede deshacer.")
            .setPositiveButton("Eliminar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    // Guardar cuál es la siguiente ANTES de borrar
                    Song sig = null;
                    if (order.size() > 1) {
                        int np = posEnOrden + 1; if (np >= order.size()) np = 0;
                        if (np < order.size() && order.get(np) < songs.size()) sig = songs.get(order.get(np));
                        if (sig == s) sig = null;
                    }
                    try { if (mp != null) { mp.stop(); mp.reset(); } } catch (Exception e) {}
                    prepared = false; pintarPlay(false);
                    boolean borrado = false;
                    try { borrado = new File(s.path).delete(); } catch (Exception e) {}
                    if (!borrado) { Toast.makeText(MainActivity.this, "No se pudo borrar (¿USB de solo lectura?)", Toast.LENGTH_LONG).show(); return; }
                    // Quitar de todas las listas en memoria
                    for (int i = songs.size() - 1; i >= 0; i--) { if (songs.get(i).path != null && songs.get(i).path.equals(s.path)) songs.remove(i); }
                    for (int i = cancionesCarpeta.size() - 1; i >= 0; i--) { if (cancionesCarpeta.get(i).path != null && cancionesCarpeta.get(i).path.equals(s.path)) cancionesCarpeta.remove(i); }
                    construirOrden();
                    Toast.makeText(MainActivity.this, "Canción eliminada", Toast.LENGTH_SHORT).show();
                    if (!songs.isEmpty()) {
                        if (sig != null) { int ix = songs.indexOf(sig); posEnOrden = (ix >= 0) ? order.indexOf(ix) : 0; }
                        else { if (posEnOrden >= order.size()) posEnOrden = 0; }
                        if (posEnOrden < 0) posEnOrden = 0;
                        cargarYReproducir();
                    }
                    try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                    actualizarHeaderLista();
                }
            }).setNegativeButton("Cancelar", null).show();
    }
    // Normaliza para búsqueda: minúsculas, sin acentos, sin guiones/puntos
    private String norm(String s) {
        if (s == null) return "";
        s = s.toLowerCase(Locale.US);
        try { s = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", ""); } catch (Throwable t) {}
        // TODO lo que no sea letra/número/ñ -> espacio (maneja . - _ | / etc.)
        s = s.replaceAll("[^a-z0-9ñ]+", " ").replaceAll("\\s+", " ").trim();
        return s;
    }
    private static final java.util.HashSet<String> BASURA = new java.util.HashSet<String>(java.util.Arrays.asList(
        "www","http","https","com","net","org","web","mp3","mp4","wav","flac","m4a",
        "descargar","download","gratis","online","free","oficial","official","video","audio",
        "hd","hq","4k","lyrics","lyric","letra","letras","full","completo","remix","xd"));
    // Limpia texto para búsqueda: quita acentos, símbolos y palabras basura (web, com, descargar, etc.)
    private String limpiarTexto(String s) {
        String[] w = norm(s).split(" ");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < w.length; i++) {
            String x = w[i];
            if (x.length() == 0 || BASURA.contains(x)) continue;
            if (x.matches("\\d{1,3}")) continue;  // números de pista sueltos
            b.append(x).append(' ');
        }
        return b.toString().trim();
    }
    // Buscar canción por VOZ (manos libres, para usar manejando)
    private static final int REQ_VOZ = 7001;
    private void buscarPorVoz() {
        try {
            android.content.Intent it = new android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            it.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            it.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-DO");
            it.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Di el nombre de la canción o artista");
            startActivityForResult(it, REQ_VOZ);
        } catch (Throwable t) {
            Toast.makeText(this, "Este radio no tiene reconocimiento de voz (falta la app de Google)", Toast.LENGTH_LONG).show();
        }
    }
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_VOZ && res == RESULT_OK && data != null) {
            try {
                java.util.ArrayList<String> r = data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
                if (r != null && !r.isEmpty()) {
                    String dicho = r.get(0);
                    // mostrar en el buscador y filtrar
                    EditText et = (EditText) findViewById(R.id.etBuscar);
                    if (et != null) et.setText(dicho);
                    filtrarBusqueda(dicho);
                    // Si hay una sola coincidencia clara, reproducirla directo
                    if (cancionesCarpeta != null && cancionesCarpeta.size() >= 1) {
                        Toast.makeText(this, "Buscando: " + dicho, Toast.LENGTH_SHORT).show();
                        // reproducir la primera coincidencia
                        reproducirDeCarpeta(0);
                    } else {
                        Toast.makeText(this, "No encontré: " + dicho, Toast.LENGTH_SHORT).show();
                    }
                }
            } catch (Exception e) {}
        }
    }
    // Busca canciones por nombre/artista/álbum/archivo en TODAS las carpetas (por palabras, sin acentos)
    private volatile int busquedaSeq = 0;
    // Prepara el texto buscable de una cancion (sin tildes, minusculas)
    private void prepararBuscable(Song s) {
        if (s.buscable != null) return;
        String b = limpiarTexto((s.title != null ? s.title : "") + " " + (s.artist != null ? s.artist : "") + " " + (s.album != null ? s.album : "") + " " + nombreDe(s));
        s.buscableJunto = b.replace(" ", "");
        s.buscable = b;
    }
    private void filtrarBusqueda(String qraw) {
        final String q = limpiarTexto(qraw);
        final int seq = ++busquedaSeq;   // cualquier busqueda vieja que siga corriendo se descarta
        if (q.length() == 0) {
            enBusqueda = false;
            if (modo == 1 && carpetaAbierta == carpetaBusqueda) { modo = 0; carpetaAbierta = null; }
            adapter.notifyDataSetChanged();
            actualizarHeaderLista();
            return;
        }
        // copia rapida de las canciones (en la pantalla); la busqueda pesada va en segundo plano
        final ArrayList<Song> todas = new ArrayList<Song>();
        for (Carpeta c : carpetas) { if (!c.esLista && c != carpetaBusqueda && c.songs != null) todas.addAll(c.songs); }
        try { txtCount.setText("Buscando..."); } catch (Exception e) {}
        new Thread(new Runnable() { public void run() {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
            final ArrayList<Song> res = new ArrayList<Song>();
            try {
                String[] palabras = q.split(" ");
                String qJunto = q.replace(" ", "");
                for (int i = 0; i < todas.size(); i++) {
                    if ((i & 127) == 0 && seq != busquedaSeq) return;   // ya escribieron otra cosa
                    Song s = todas.get(i);
                    prepararBuscable(s);
                    String texto = s.buscable;
                    boolean ok = true;
                    for (int k = 0; k < palabras.length; k++) { if (palabras[k].length() > 0 && texto.indexOf(palabras[k]) < 0) { ok = false; break; } }
                    if (!ok && qJunto.length() >= 2 && s.buscableJunto.indexOf(qJunto) >= 0) ok = true;   // busqueda "pegada" desde 2 letras
                    if (ok) res.add(s);
                }
            } catch (Throwable e) {}
            runOnUiThread(new Runnable() { public void run() {
                if (seq != busquedaSeq) return;
                try {
                    enBusqueda = true;
                    if (carpetaBusqueda == null) { carpetaBusqueda = new Carpeta(); carpetaBusqueda.name = "Búsqueda"; carpetaBusqueda.esLista = false; }
                    carpetaBusqueda.songs = res;
                    cancionesCarpeta = res;
                    carpetaAbierta = carpetaBusqueda;
                    modo = 1;
                    adapter.notifyDataSetChanged();
                    try { list.setSelection(0); } catch (Exception e) {}
                    try { txtCount.setText("Resultados: " + res.size()); } catch (Exception e) {}
                } catch (Throwable e) {}
            }});
        }}).start();
    }

    // Trae VARIAS URLs de carátula (iTunes + Deezer) para poder elegir otra distinta
    private void urlsDeItunes(String term, java.util.ArrayList<String> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("http://itunes.apple.com/search?media=music&entity=song&limit=8&term=" + q);
            if (json == null) json = httpGet("https://itunes.apple.com/search?media=music&entity=song&limit=8&term=" + q);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("results");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                String art = arr.getJSONObject(i).optString("artworkUrl100", "");
                if (art.length() > 0) { art = art.replace("100x100", pxCal()); if (!out.contains(art)) out.add(art); }
            }
        } catch (Exception e) {}
    }
    private void urlsDeDeezer(String term, java.util.ArrayList<String> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("http://api.deezer.com/search?limit=8&q=" + q);
            if (json == null) json = httpGet("https://api.deezer.com/search?limit=8&q=" + q);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("data");
            if (arr == null) return;
            String key = optCalidad.equals("maxima") ? "cover_xl" : optCalidad.equals("normal") ? "cover_medium" : "cover_big";
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject alb = arr.getJSONObject(i).optJSONObject("album");
                if (alb == null) continue;
                String art = alb.optString(key, alb.optString("cover_big", alb.optString("cover", "")));
                if (art.length() > 0 && !out.contains(art)) out.add(art);
            }
        } catch (Exception e) {}
    }
    private java.util.ArrayList<String> candidatosUrls(Song s) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        java.util.ArrayList<String> terminos = terminosBusqueda(s);
        for (int i = 0; i < terminos.size() && out.size() < 15; i++) {
            urlsDeItunes(terminos.get(i), out);
            urlsDeDeezer(terminos.get(i), out);
        }
        return out;
    }
    private byte[] bajarUrl(String art) {
        if (art == null || art.length() == 0) return null;
        String artHttp = art.startsWith("https://") ? "http://" + art.substring(8) : art;
        byte[] img = httpGetBytes(artHttp);
        if (img == null && !artHttp.equals(art)) img = httpGetBytes(art);
        return img;
    }

    // 4 toques: busca la carátula. Si repites, va CAMBIANDO a otra distinta ("Carátula 2 de 6"...)
    private void buscarCaratulaDirecto() {
        final Song s = cancionActual();
        if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        if (!hayInternet()) { Toast.makeText(this, "Sin internet", Toast.LENGTH_SHORT).show(); return; }
        Toast.makeText(this, "Buscando carátula…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                java.util.ArrayList<String> urls = candidatosArt.get(s.path);
                if (urls == null || urls.isEmpty()) {
                    urls = candidatosUrls(s);
                    if (urls != null && !urls.isEmpty()) { candidatosArt.put(s.path, urls); indiceArt.put(s.path, -1); }
                }
                final java.util.ArrayList<String> lista = urls;
                if (lista == null || lista.isEmpty()) {
                    runOnUiThread(new Runnable(){ public void run(){ Toast.makeText(MainActivity.this, "No se encontró carátula para \"" + nombreDe(s) + "\"", Toast.LENGTH_LONG).show(); }});
                    return;
                }
                int idx = indiceArt.containsKey(s.path) ? indiceArt.get(s.path) : -1;
                byte[] img = null; int intentos = 0;
                while (intentos < lista.size()) {
                    idx = (idx + 1) % lista.size();
                    img = bajarUrl(lista.get(idx));
                    intentos++;
                    if (img != null) break;
                }
                indiceArt.put(s.path, idx);
                final byte[] fimg = img; final int fidx = idx; final int total = lista.size();
                if (fimg != null) { artCache.put(s.path, fimg); if (optEmbed) embedArt(s, fimg); }
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (fimg != null) {
                            refrescarSiActual(s);
                            try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                            Toast.makeText(MainActivity.this, "Carátula " + (fidx + 1) + " de " + total + " (4 toques = otra)", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this, "No se pudo descargar la carátula", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }).start();
    }
    private void cambiarCaratula() {
        final Song s = cancionActual();
        if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        int pad = (int) (14 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        final EditText etTit = new EditText(this);
        etTit.setHint("Nombre de la canción");
        etTit.setText(s.title != null ? s.title : "");
        final EditText etArt = new EditText(this);
        tecladoEnCampo(etTit); tecladoEnCampo(etArt);
        etArt.setHint("Artista");
        etArt.setText(s.artist != null && !s.artist.equals("Desconocido") ? s.artist : "");
        box.addView(etTit);
        box.addView(etArt);
        Button btnSug = new Button(this);
        btnSug.setText("Sugerir nombre correcto (internet)");
        box.addView(btnSug);
        final android.app.AlertDialog dlgCar = new AlertDialog.Builder(this).setTitle("Carátula y nombre").setView(box)
            .setPositiveButton("Ver carátulas disponibles", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    buscarCaratulas(s, etTit.getText().toString().trim(), etArt.getText().toString().trim());
                }
            })
            .setNeutralButton("Solo guardar nombre", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    guardarNombre(s, etTit.getText().toString().trim(), etArt.getText().toString().trim());
                }
            })
            .setNegativeButton("Cancelar", null).create();
        try { dlgCar.getWindow().setGravity(android.view.Gravity.TOP); } catch (Exception e) {}   // arriba, el teclado va abajo (no se tapan)
        dlgCar.show();
        btnSug.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { try { dlgCar.dismiss(); } catch (Exception e) {} sugerirNombre(s); }
        });
    }
    private byte[] artActual(Song s) {
        if (artCache.containsKey(s.path)) return artCache.get(s.path);
        try { MediaMetadataRetriever r = new MediaMetadataRetriever(); r.setDataSource(s.path); byte[] p = r.getEmbeddedPicture(); try { r.release(); } catch (Exception e) {} return p; } catch (Exception e) { return null; }
    }
    // ==== SUGERIR NOMBRE CORRECTO (busca en iTunes/Deezer y muestra opciones con carátula) ====
    // ===== EXAMINAR Y CORREGIR TODOS LOS NOMBRES DEL USB =====
    private java.util.ArrayList<Song> corrList;
    private java.util.ArrayList<String[]> corrProp;   // [titulo, artista, url] por cada cancion
    private boolean[] corrAprob;
    private boolean corrCancelar = false;

    private void examinarNombres() {
        if (!hayInternet()) { Toast.makeText(this, "Necesitas internet para examinar los nombres", Toast.LENGTH_LONG).show(); return; }
        final java.util.ArrayList<Song> todas = new java.util.ArrayList<Song>();
        for (Carpeta c : carpetas) if (!c.esLista) todas.addAll(c.songs);
        if (todas.isEmpty()) { Toast.makeText(this, "No hay canciones para examinar", Toast.LENGTH_SHORT).show(); return; }
        corrCancelar = false;
        final android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setTitle("Examinando nombres");
        pd.setMessage("Buscando en internet...");
        pd.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(todas.size());
        pd.setCancelable(true);
        pd.setButton(android.app.ProgressDialog.BUTTON_NEGATIVE, "Detener", new android.content.DialogInterface.OnClickListener(){
            public void onClick(android.content.DialogInterface d, int w){ corrCancelar = true; }
        });
        pd.show();
        new Thread(new Runnable(){
            public void run(){
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                final java.util.ArrayList<Song> lst = new java.util.ArrayList<Song>();
                final java.util.ArrayList<String[]> prop = new java.util.ArrayList<String[]>();
                for (int i = 0; i < todas.size(); i++) {
                    if (corrCancelar) break;
                    final Song s = todas.get(i);
                    final int idx = i + 1;
                    runOnUiThread(new Runnable(){ public void run(){ pd.setProgress(idx); pd.setMessage(nombreDe(s)); }});
                    String[] mej = mejorSugerencia(s);
                    if (mej != null) {
                        // solo proponer si el nombre nuevo es distinto al actual
                        String nuevo = (mej[1].length() > 0 ? mej[1] + " - " + mej[0] : mej[0]);
                        if (!nuevo.equalsIgnoreCase(nombreDe(s))) { lst.add(s); prop.add(mej); }
                    }
                    try { Thread.sleep(200); } catch (Exception e) {}
                }
                runOnUiThread(new Runnable(){
                    public void run(){
                        try { pd.dismiss(); } catch (Exception e) {}
                        if (lst.isEmpty()) { Toast.makeText(MainActivity.this, "No se encontraron mejoras (o ya estan bien)", Toast.LENGTH_LONG).show(); return; }
                        corrList = lst; corrProp = prop; corrAprob = new boolean[lst.size()];
                        for (int k = 0; k < corrAprob.length; k++) corrAprob[k] = true;
                        mostrarListaCorreccion();
                    }
                });
            }
        }).start();
    }

    private String[] mejorSugerencia(Song s) {
        String artista = (s.artist != null && !s.artist.equalsIgnoreCase("Desconocido")) ? s.artist.trim() : "";
        String cancion = (s.title != null) ? s.title.trim() : "";
        String base = nombreParaPartir(s);
        if (artista.length() == 0 && base.indexOf("-") >= 0) {
            String[] pz = base.split("\\s*-\\s*");
            if (pz.length >= 2) { artista = pz[0].trim(); cancion = pz[pz.length - 1].trim(); }
        }
        if (cancion.length() == 0) cancion = base;
        java.util.ArrayList<String[]> items = new java.util.ArrayList<String[]>();
        if (artista.length() > 0 && cancion.length() > 0) sugItunes(limpiarBusqueda(artista + " " + cancion), items);
        if (items.isEmpty() && cancion.length() > 0) sugItunes(limpiarBusqueda(cancion), items);
        if (items.isEmpty() && artista.length() > 0 && cancion.length() > 0) sugDeezer(limpiarBusqueda(artista + " " + cancion), items);
        if (items.isEmpty() && cancion.length() > 0) sugDeezer(limpiarBusqueda(cancion), items);
        if (items.isEmpty()) return null;
        return items.get(0);   // [titulo, artista, url]
    }

    private void mostrarListaCorreccion() {
        final float d = getResources().getDisplayMetrics().density;
        android.widget.ListView lv = new android.widget.ListView(this);
        final android.widget.BaseAdapter ad = new android.widget.BaseAdapter(){
            public int getCount(){ return corrList.size(); }
            public Object getItem(int i){ return null; }
            public long getItemId(int i){ return i; }
            public View getView(final int i, View cv, ViewGroup pp){
                android.widget.LinearLayout row = new android.widget.LinearLayout(MainActivity.this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                int pd2 = (int)(8*d); row.setPadding(pd2,pd2,pd2,pd2);
                final android.widget.CheckBox cb = new android.widget.CheckBox(MainActivity.this);
                cb.setChecked(corrAprob[i]);
                cb.setOnClickListener(new View.OnClickListener(){ public void onClick(View v){ corrAprob[i] = cb.isChecked(); }});
                android.widget.LinearLayout col = new android.widget.LinearLayout(MainActivity.this);
                col.setOrientation(android.widget.LinearLayout.VERTICAL);
                android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(0, -2, 1f);
                clp.leftMargin = (int)(8*d); col.setLayoutParams(clp);
                TextView t1 = new TextView(MainActivity.this);
                t1.setText(nombreDe(corrList.get(i))); t1.setTextColor(0xFF8B8B9A); t1.setTextSize(12); t1.setSingleLine(true);
                TextView t2 = new TextView(MainActivity.this);
                String[] mj = corrProp.get(i);
                t2.setText("-> " + (mj[1].length()>0 ? mj[1] + " - " + mj[0] : mj[0]));
                t2.setTextColor(0xFFFFC107); t2.setTextSize(14); t2.setTypeface(null, android.graphics.Typeface.BOLD);
                col.addView(t1); col.addView(t2);
                row.addView(cb); row.addView(col);
                return row;
            }
        };
        lv.setAdapter(ad);
        new AlertDialog.Builder(this)
            .setTitle("Revisa y aplica (" + corrList.size() + ")")
            .setView(lv)
            .setPositiveButton("Aplicar marcados", new android.content.DialogInterface.OnClickListener(){
                public void onClick(android.content.DialogInterface dg, int w){ aplicarCorrecciones(); }
            })
            .setNegativeButton("Cancelar", null).show();
    }

    private void aplicarCorrecciones() {
        final android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setTitle("Aplicando");
        pd.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(corrList.size());
        pd.setCancelable(false);
        pd.show();
        new Thread(new Runnable(){
            public void run(){
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                int hechos = 0;
                final int total = corrList.size();
                for (int i = 0; i < corrList.size(); i++) {
                    if (!corrAprob[i]) { final int idx0 = i + 1; runOnUiThread(new Runnable(){ public void run(){ pd.setProgress(idx0); }}); continue; }
                    final int idx = i + 1;
                    Song s = corrList.get(i);
                    String[] mj = corrProp.get(i);
                    String tit = mj[0], art = mj[1], url = mj[2];
                    final String nombreNuevo = (art.length() > 0 ? art + " - " + tit : tit);
                    final int hechosAhora = hechos + 1;
                    runOnUiThread(new Runnable(){ public void run(){ pd.setProgress(idx); pd.setMessage("Cambiando " + hechosAhora + "/" + total + ":\n" + nombreNuevo); }});
                    s.title = tit; if (art.length() > 0) s.artist = art; s.buscable = null;
                    String nombreArch = nombreNuevo;
                    renombrarEnUsb(s, nombreArch);
                    byte[] img = (url != null && url.length() > 0) ? bajarUrl(url) : null;
                    if (img != null) { synchronized (artCache) { artCache.put(s.path, img); } }
                    embedArt(s, img);   // escribe titulo/artista (y caratula si hay) dentro del MP3
                    hechos++;
                    try { Thread.sleep(120); } catch (Exception e) {}
                }
                final int fh = hechos;
                runOnUiThread(new Runnable(){
                    public void run(){
                        try { pd.dismiss(); } catch (Exception e) {}
                        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                        refrescarSiActual(cancionActual());
                        Toast.makeText(MainActivity.this, "\u2713 Completado: " + fh + " nombre(s) corregido(s)", Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    private boolean renombrarEnUsb(Song s, String nuevoSinExt) {
        try {
            File viejo = new File(s.path);
            if (!viejo.exists()) return false;
            String ext = "";
            int dot = s.path.lastIndexOf('.');
            if (dot > 0) ext = s.path.substring(dot);
            String limpio = sanearArchivo(nuevoSinExt);
            if (limpio.length() == 0) return false;
            File nuevo = new File(viejo.getParent(), limpio + ext);
            if (nuevo.exists() && !nuevo.getAbsolutePath().equals(viejo.getAbsolutePath())) {
                limpio = limpio + " " + (System.currentTimeMillis() % 1000);
                nuevo = new File(viejo.getParent(), limpio + ext);
            }
            boolean ok = viejo.renameTo(nuevo);
            if (ok) s.path = nuevo.getAbsolutePath();
            return ok;
        } catch (Exception e) { return false; }
    }
    private String sanearArchivo(String n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c) || c==' ' || c=='-' || c=='_' || c=='(' || c==')' || c=='[' || c==']' || c=='&' || c=='\'') b.append(c);
        }
        return b.toString().replaceAll("\\s+", " ").trim();
    }

    private void sugItunes(String term, java.util.ArrayList<String[]> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("http://itunes.apple.com/search?media=music&entity=song&limit=8&term=" + q);
            if (json == null) json = httpGet("https://itunes.apple.com/search?media=music&entity=song&limit=8&term=" + q);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("results");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                String tit = o.optString("trackName", "");
                String art = o.optString("artistName", "");
                String url = o.optString("artworkUrl100", "").replace("100x100", pxCal());
                if (tit.length() > 0) out.add(new String[]{ tit, art, url });
            }
        } catch (Exception e) {}
    }
    private void sugDeezer(String term, java.util.ArrayList<String[]> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("http://api.deezer.com/search?limit=8&q=" + q);
            if (json == null) json = httpGet("https://api.deezer.com/search?limit=8&q=" + q);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("data");
            if (arr == null) return;
            String key = optCalidad.equals("maxima") ? "cover_xl" : optCalidad.equals("normal") ? "cover_medium" : "cover_big";
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                String tit = o.optString("title", "");
                org.json.JSONObject a = o.optJSONObject("artist"); String art = (a != null) ? a.optString("name", "") : "";
                org.json.JSONObject alb = o.optJSONObject("album");
                String url = (alb != null) ? alb.optString(key, alb.optString("cover_big", "")) : "";
                if (tit.length() > 0) out.add(new String[]{ tit, art, url });
            }
        } catch (Exception e) {}
    }
    // Tercera fuente: MusicBrainz (nombres) + Cover Art Archive (carátulas). Gratis y enorme.
    private void sugMusicBrainz(String term, java.util.ArrayList<String[]> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("https://musicbrainz.org/ws/2/recording/?query=" + q + "&fmt=json&limit=6");
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("recordings");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                String tit = o.optString("title", "");
                String art = "";
                org.json.JSONArray ac = o.optJSONArray("artist-credit");
                if (ac != null && ac.length() > 0) art = ac.getJSONObject(0).optString("name", "");
                String url = "";
                org.json.JSONArray rel = o.optJSONArray("releases");
                if (rel != null && rel.length() > 0) {
                    String mbid = rel.getJSONObject(0).optString("id", "");
                    if (mbid.length() > 0) url = "https://coverartarchive.org/release/" + mbid + "/front-250";
                }
                if (tit.length() > 0) out.add(new String[]{ tit, art, url });
            }
        } catch (Exception e) {}
    }
    private void sugerirNombre(final Song s) {
        if (s == null) { Toast.makeText(this, "Pon una canción primero", Toast.LENGTH_SHORT).show(); return; }
        // Armar artista y canción lo mejor posible
        String artista = (s.artist != null && !s.artist.equalsIgnoreCase("Desconocido")) ? s.artist.trim() : "";
        String cancion = (s.title != null) ? s.title.trim() : "";
        String base = nombreParaPartir(s);
        if (artista.length() == 0 && base.indexOf("-") >= 0) {
            String[] pz = base.split("\\s*-\\s*");
            if (pz.length >= 2) { artista = pz[0].trim(); cancion = pz[pz.length - 1].trim(); }
        }
        if (cancion.length() == 0) cancion = base;
        buscarSugerenciasCon(s, artista, cancion);
    }
    private void buscarSugerenciasCon(final Song s, final String artista, final String cancion) {
        if (!hayInternet()) { Toast.makeText(this, "Necesitas internet para sugerir el nombre", Toast.LENGTH_SHORT).show(); return; }
        Toast.makeText(this, "Buscando el nombre correcto…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                java.util.ArrayList<String> terms = new java.util.ArrayList<String>();
                if (artista.length() > 0 && cancion.length() > 0) terms.add(limpiarBusqueda(artista + " " + cancion));
                if (cancion.length() > 0) terms.add(limpiarBusqueda(cancion));
                if (artista.length() > 0) terms.add(limpiarBusqueda(artista));
                final java.util.ArrayList<String[]> items = new java.util.ArrayList<String[]>();
                for (int ti = 0; ti < terms.size() && items.size() < 12; ti++) {
                    String term = terms.get(ti);
                    if (term == null || term.length() == 0) continue;
                    sugItunes(term, items);
                    sugDeezer(term, items);
                }
                sugMusicBrainz(artista.length() > 0 ? limpiarBusqueda(artista + " " + cancion) : limpiarBusqueda(cancion), items);
                java.util.HashSet<String> vistos = new java.util.HashSet<String>();
                java.util.ArrayList<String[]> unicos = new java.util.ArrayList<String[]>();
                for (int i = 0; i < items.size(); i++) {
                    String clave = (items.get(i)[0] + "|" + items.get(i)[1]).toLowerCase();
                    if (vistos.add(clave)) unicos.add(items.get(i));
                }
                items.clear(); items.addAll(unicos);
                while (items.size() > 10) items.remove(items.size() - 1);
                final java.util.ArrayList<android.graphics.Bitmap> thumbs = new java.util.ArrayList<android.graphics.Bitmap>();
                for (int i = 0; i < items.size(); i++) {
                    byte[] b = bajarUrl(items.get(i)[2]);
                    thumbs.add(b != null ? decodeEscalado(b, 160) : null);
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (items.isEmpty()) { pedirBusquedaManual(s, artista, cancion); return; }
                        mostrarSugerencias(s, items, thumbs);
                    }
                });
            }
        }).start();
    }
    // Si no encontró nada, dejar que el usuario escriba el artista y la canción
    private void pedirBusquedaManual(final Song s, String artistaIni, String cancionIni) {
        float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16*d); box.setPadding(pad, pad, pad, pad);
        TextView msg = new TextView(this);
        msg.setText("No se encontró nada. Escribe el artista y la canción para buscar:");
        msg.setTextColor(0xFFB8B8C6); msg.setTextSize(13);
        final android.widget.EditText etA = new android.widget.EditText(this);
        etA.setHint("Artista"); etA.setText(artistaIni != null ? artistaIni : ""); etA.setSingleLine(true);
        final android.widget.EditText etC = new android.widget.EditText(this);
        etC.setHint("Canción"); etC.setText(cancionIni != null ? cancionIni : ""); etC.setSingleLine(true);
        tecladoEnCampo(etA); tecladoEnCampo(etC);   // usar NUESTRO teclado (con Borrar), no el del radio
        box.addView(msg); box.addView(etA); box.addView(etC);
        android.app.AlertDialog dCar = new AlertDialog.Builder(this).setTitle("Buscar nombre correcto").setView(box)
            .setPositiveButton("Buscar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface dg, int w) {
                    cerrarTecladoPopup();
                    buscarSugerenciasCon(s, etA.getText().toString().trim(), etC.getText().toString().trim());
                }
            })
            .setNegativeButton("Cancelar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface dg, int w) { cerrarTecladoPopup(); }
            }).create();
        try { dCar.getWindow().setGravity(android.view.Gravity.TOP); } catch (Exception e) {}
        dCar.show();
    }
    private void mostrarSugerencias(final Song s, final java.util.ArrayList<String[]> items, final java.util.ArrayList<android.graphics.Bitmap> thumbs) {
        final float d = getResources().getDisplayMetrics().density;
        android.widget.ListView lv = new android.widget.ListView(this);
        lv.setAdapter(new BaseAdapter() {
            public int getCount() { return items.size(); }
            public Object getItem(int i) { return null; }
            public long getItemId(int i) { return i; }
            public View getView(int i, View cv, ViewGroup p) {
                android.widget.LinearLayout row = new android.widget.LinearLayout(MainActivity.this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                int pd = (int) (8 * d); row.setPadding(pd, pd, pd, pd);
                ImageView iv = new ImageView(MainActivity.this);
                int sz = (int) (56 * d);
                iv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(sz, sz));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                if (thumbs.get(i) != null) iv.setImageBitmap(thumbs.get(i)); else iv.setImageDrawable(new ColorDrawable(0xFF262633));
                android.widget.LinearLayout col = new android.widget.LinearLayout(MainActivity.this);
                col.setOrientation(android.widget.LinearLayout.VERTICAL);
                android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                clp.leftMargin = (int) (12 * d); col.setLayoutParams(clp);
                TextView t1 = new TextView(MainActivity.this);
                t1.setText(items.get(i)[0]); t1.setTextColor(0xFFF4F4F8); t1.setTextSize(16); t1.setTypeface(null, android.graphics.Typeface.BOLD); t1.setSingleLine(true);
                TextView t2 = new TextView(MainActivity.this);
                t2.setText(items.get(i)[1]); t2.setTextColor(0xFF8B8B9A); t2.setTextSize(13); t2.setSingleLine(true);
                col.addView(t1); col.addView(t2);
                row.addView(iv); row.addView(col);
                return row;
            }
        });
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle("Toca el nombre correcto").setView(lv).setNegativeButton("Cancelar", null).create();
        lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                try { dlg.dismiss(); } catch (Exception e) {}
                final String tit = items.get(pos)[0], art = items.get(pos)[1], url = items.get(pos)[2];
                new AlertDialog.Builder(MainActivity.this)
                    .setTitle(tit + (art.length() > 0 ? " - " + art : ""))
                    .setItems(new String[]{ "Solo corregir el nombre", "Nombre + carátula" }, new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface dd, int w) {
                            final boolean conCaratula = (w == 1);
                            s.title = tit; if (art.length() > 0) s.artist = art; s.buscable = null;
                            txtTitle.setText(s.title);
                            txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
                            if (eqNombre != null) eqNombre.setInfo(s.artist, s.title);
                            Toast.makeText(MainActivity.this, conCaratula ? "Corrigiendo y bajando carátula…" : "Guardando el nombre…", Toast.LENGTH_SHORT).show();
                            new Thread(new Runnable() {
                                public void run() {
                                    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception e) {}
                                    byte[] img = conCaratula ? bajarUrl(url) : null;
                                    if (img != null) { synchronized (artCache) { artCache.put(s.path, img); } }
                                    final byte[] paraEmbeber = (conCaratula && img != null) ? img : artActual(s);
                                    if (optEmbed) embedArt(s, paraEmbeber);
                                    runOnUiThread(new Runnable() {
                                        public void run() {
                                            refrescarSiActual(s);
                                            try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                                            Toast.makeText(MainActivity.this, conCaratula ? "Nombre y carátula corregidos" : "Nombre corregido", Toast.LENGTH_SHORT).show();
                                        }
                                    });
                                }
                            }).start();
                        }
                    }).show();
            }
        });
        dlg.show();
    }

    private void aplicarNombre(Song s, String tit, String art) {
        if (tit != null && tit.length() > 0) s.title = tit;
        if (art != null && art.length() > 0) s.artist = art;
        s.buscable = null;
    }
    private void guardarNombre(final Song s, final String tit, final String art) {
        Toast.makeText(this, "Guardando…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                aplicarNombre(s, tit, art);
                final boolean ok = optEmbed ? embedArt(s, artActual(s)) : true;
                runOnUiThread(new Runnable() {
                    public void run() {
                        txtTitle.setText(s.title);
                        txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
                        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                        Toast.makeText(MainActivity.this, ok ? "Nombre guardado" : "No se pudo escribir el MP3", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }).start();
    }
    // Trae la FOTO DEL ARTISTA desde Deezer (cuando no hay portada del álbum)
    private void urlsFotoArtista(String artista, java.util.ArrayList<String> out) {
        try {
            String q = URLEncoder.encode(artista, "UTF-8");
            String json = httpGet("http://api.deezer.com/search/artist?limit=6&q=" + q);
            if (json == null) json = httpGet("https://api.deezer.com/search/artist?limit=6&q=" + q);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("data");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject a = arr.getJSONObject(i);
                String pic = a.optString("picture_xl", a.optString("picture_big", a.optString("picture_medium", "")));
                if (pic.length() > 0 && !out.contains(pic)) out.add(pic);
            }
        } catch (Exception e) {}
    }
    // Carátulas desde MusicBrainz + Cover Art Archive (capa extra)
    private void urlsMusicBrainz(String term, java.util.ArrayList<String> out) {
        try {
            String q = URLEncoder.encode(term, "UTF-8");
            String json = httpGet("https://musicbrainz.org/ws/2/release/?query=" + q + "&fmt=json&limit=5");
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(json).optJSONArray("releases");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                String mbid = arr.getJSONObject(i).optString("id", "");
                if (mbid.length() > 0) {
                    String u = "https://coverartarchive.org/release/" + mbid + "/front-500";
                    if (!out.contains(u)) out.add(u);
                }
            }
        } catch (Exception e) {}
    }
    private void buscarCaratulas(final Song s, final String titIn, final String artIn) {
        Toast.makeText(this, "Buscando carátulas…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                // Derivar artista y canción (si el nombre viene junto con guión: "Artista - Canción")
                String art = artIn.trim(), tit = titIn.trim();
                if (art.length() == 0 && tit.indexOf("-") >= 0) {
                    String[] pz = tit.split("\\s*-\\s*");
                    if (pz.length >= 2) { art = pz[0].trim(); tit = pz[pz.length - 1].trim(); }
                }
                String artL = limpiarBusqueda(art), titL = limpiarBusqueda(tit);
                final java.util.ArrayList<String> urls = new java.util.ArrayList<String>();
                // Capa 1: artista + canción (portada del álbum, lo más exacto)
                if (artL.length() > 0 && titL.length() > 0) { urlsDeItunes(artL + " " + titL, urls); urlsDeDeezer(artL + " " + titL, urls); }
                // Capa 2: solo la canción
                if (titL.length() > 0) { urlsDeItunes(titL, urls); urlsDeDeezer(titL, urls); }
                // Capa 3: solo el artista (otros álbumes del artista)
                if (artL.length() > 0) { urlsDeItunes(artL, urls); urlsDeDeezer(artL, urls); }
                // Capa 4: MusicBrainz (más carátulas)
                if (artL.length() > 0 && titL.length() > 0) urlsMusicBrainz(artL + " " + titL, urls);
                else if (titL.length() > 0) urlsMusicBrainz(titL, urls);
                // Capa 5: FOTO del artista (último recurso)
                if (artL.length() > 0) urlsFotoArtista(artL, urls);
                while (urls.size() > 12) urls.remove(urls.size() - 1);
                final java.util.ArrayList<byte[]> bytesList = new java.util.ArrayList<byte[]>();
                final java.util.ArrayList<android.graphics.Bitmap> thumbs = new java.util.ArrayList<android.graphics.Bitmap>();
                for (int i = 0; i < urls.size(); i++) {
                    byte[] b = bajarUrl(urls.get(i));
                    if (b == null) continue;
                    android.graphics.Bitmap th = decodeEscalado(b, 240);
                    if (th == null) continue;
                    bytesList.add(b); thumbs.add(th);
                }
                final String titF = titIn, artF = artIn;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (thumbs.isEmpty()) { Toast.makeText(MainActivity.this, "No se encontraron carátulas para esa búsqueda", Toast.LENGTH_SHORT).show(); return; }
                        mostrarSelectorVisual(s, bytesList, thumbs, titF, artF);
                    }
                });
            }
        }).start();
    }
    // Muestra las carátulas en cuadrícula para elegir la correcta con el dedo
    private void mostrarSelectorVisual(final Song s, final java.util.ArrayList<byte[]> bytesList, final java.util.ArrayList<android.graphics.Bitmap> thumbs, final String tit, final String art) {
        float d = getResources().getDisplayMetrics().density;
        final android.widget.GridView g = new android.widget.GridView(this);
        g.setNumColumns(3);
        int pad = (int) (8 * d);
        g.setPadding(pad, pad, pad, pad);
        g.setHorizontalSpacing(pad); g.setVerticalSpacing(pad);
        final int sz = (int) (94 * d);
        g.setAdapter(new BaseAdapter() {
            public int getCount() { return thumbs.size(); }
            public Object getItem(int i) { return null; }
            public long getItemId(int i) { return i; }
            public View getView(int i, View cv, ViewGroup p) {
                ImageView iv = (cv instanceof ImageView) ? (ImageView) cv : new ImageView(MainActivity.this);
                iv.setLayoutParams(new android.widget.AbsListView.LayoutParams(sz, sz));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(thumbs.get(i));
                return iv;
            }
        });
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle("Toca la carátula correcta").setView(g).setNegativeButton("Cancelar", null).create();
        g.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                try { dlg.dismiss(); } catch (Exception e) {}
                byte[] img = bytesList.get(pos);
                aplicarNombre(s, tit, art);
                artCache.put(s.path, img);
                if (optEmbed) embedArt(s, img);
                txtTitle.setText(s.title);
                txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
                try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                refrescarSiActual(s);
                Toast.makeText(MainActivity.this, "Carátula guardada", Toast.LENGTH_SHORT).show();
            }
        });
        dlg.show();
    }
    private void aplicarCaratula(final Song s, final String url, final String tit, final String art) {
        Toast.makeText(this, "Bajando carátula…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                final byte[] img = httpGetBytes(url);
                if (img != null) {
                    aplicarNombre(s, tit, art);
                    artCache.put(s.path, img);
                    if (optEmbed) embedArt(s, img);
                    runOnUiThread(new Runnable() { public void run() {
                        txtTitle.setText(s.title);
                        txtArtist.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "Desconocido");
                        try { adapter.notifyDataSetChanged(); } catch (Exception e) {}
                        refrescarSiActual(s);
                        Toast.makeText(MainActivity.this, "Carátula y nombre guardados", Toast.LENGTH_SHORT).show();
                    } });
                } else runOnUiThread(new Runnable() { public void run() { Toast.makeText(MainActivity.this, "No se pudo bajar", Toast.LENGTH_SHORT).show(); } });
            }
        }).start();
    }

    // Descargar carátula de UNA canción (al sonar)
    private void descargarArtDe(final Song s) {
        new Thread(new Runnable() {
            public void run() {
                if (tieneArtEmbebida(s) || artCache.containsKey(s.path)) return;
                byte[] img = descargarArt(s);
                if (img != null) {
                    artCache.put(s.path, img);
                    if (optEmbed) embedArt(s, img);
                    runOnUiThread(new Runnable(){ public void run(){ refrescarSiActual(s); }});
                }
            }
        }).start();
    }

    // Opciones de una lista (renombrar / borrar)
    private void opcionesLista(final int pos) {
        if (pos < 0 || pos >= nombresListas.size()) return;
        final String n = nombresListas.get(pos);
        final boolean esFav = n.equals("Favoritas");
        final String[] ops = esFav
            ? new String[]{ "Ordenar A-Z", "Ordenar por artista", "Vaciar lista" }
            : new String[]{ "Renombrar", "Ordenar A-Z", "Ordenar por artista", "Subir", "Bajar", "Vaciar lista", "Borrar" };
        new AlertDialog.Builder(this).setTitle(n).setItems(ops, new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) {
                if (esFav) {
                    if (w == 0) ordenarLista(n, 0);
                    else if (w == 1) ordenarLista(n, 1);
                    else vaciarLista(n);
                } else {
                    switch (w) {
                        case 0: renombrarLista(n); break;
                        case 1: ordenarLista(n, 0); break;
                        case 2: ordenarLista(n, 1); break;
                        case 3: moverLista(pos, -1); break;
                        case 4: moverLista(pos, 1); break;
                        case 5: vaciarLista(n); break;
                        case 6: borrarLista(n); break;
                    }
                }
            }
        }).show();
    }
    // Mover una lista arriba/abajo (dir = -1 sube, +1 baja). Favoritas queda fija en el tope.
    private void moverLista(int pos, int dir) {
        int j = pos + dir;
        if (pos <= 0 || j <= 0 || pos >= nombresListas.size() || j >= nombresListas.size()) return;
        String tmp = nombresListas.get(pos); nombresListas.set(pos, nombresListas.get(j)); nombresListas.set(j, tmp);
        guardarOrdenListas();
        adapter.notifyDataSetChanged();
    }
    private void guardarOrdenListas() {
        org.json.JSONArray a = new org.json.JSONArray();
        for (int i = 0; i < nombresListas.size(); i++) { if (!nombresListas.get(i).equals("Favoritas")) a.put(nombresListas.get(i)); }
        prefs.edit().putString("ordenListas", a.toString()).apply();
    }
    // Ordena las canciones dentro de la lista (criterio 0 = título, 1 = artista)
    private void ordenarLista(final String n, final int criterio) {
        try {
            org.json.JSONArray a = listas.getJSONArray(n);
            java.util.ArrayList<String> rutas = new java.util.ArrayList<String>();
            for (int i = 0; i < a.length(); i++) rutas.add(a.optString(i));
            java.util.Collections.sort(rutas, new java.util.Comparator<String>() {
                public int compare(String p1, String p2) {
                    return claveOrden(songPorRuta(p1), criterio).compareToIgnoreCase(claveOrden(songPorRuta(p2), criterio));
                }
            });
            org.json.JSONArray na = new org.json.JSONArray();
            for (int i = 0; i < rutas.size(); i++) na.put(rutas.get(i));
            listas.put(n, na); guardarListas();
            if (modo == 1 && carpetaAbierta != null && carpetaAbierta.esLista && n.equals(carpetaAbierta.name)) {
                ArrayList<Song> arr = new ArrayList<Song>();
                for (int i = 0; i < na.length(); i++) { Song s = songPorRuta(na.optString(i)); if (s != null) arr.add(s); }
                carpetaAbierta.songs = arr; cancionesCarpeta = arr; adapter.notifyDataSetChanged();
            }
            Toast.makeText(this, "Lista ordenada", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {}
    }
    private String claveOrden(Song s, int criterio) {
        if (s == null) return "";
        if (criterio == 1) return (s.artist != null ? s.artist : "") + " " + (s.title != null ? s.title : "");
        return (s.title != null && s.title.length() > 0) ? s.title : nombreDe(s);
    }
    private void vaciarLista(final String n) {
        new AlertDialog.Builder(this).setMessage("¿Quitar TODAS las canciones de \"" + n + "\"?\n(La lista no se borra, queda vacía.)")
            .setPositiveButton("Vaciar", new android.content.DialogInterface.OnClickListener() {
                public void onClick(android.content.DialogInterface d, int w) {
                    try { listas.put(n, new org.json.JSONArray()); guardarListas(); } catch (Exception e) {}
                    if (modo == 1 && carpetaAbierta != null && carpetaAbierta.esLista && n.equals(carpetaAbierta.name)) {
                        carpetaAbierta.songs = new ArrayList<Song>(); cancionesCarpeta = carpetaAbierta.songs;
                    }
                    calcularPortadasListas(); adapter.notifyDataSetChanged(); actualizarHeaderLista();
                }
            }).setNegativeButton("Cancelar", null).show();
    }
    private void renombrarLista(final String n) {
        final EditText et = new EditText(this); et.setText(n); tecladoEnCampo(et);
        new AlertDialog.Builder(this).setTitle("Nuevo nombre").setView(et).setPositiveButton("Guardar", new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) {
                String nn = et.getText().toString().trim();
                if (nn.length() > 0 && !nn.equals(n)) {
                    try { listas.put(nn, listas.getJSONArray(n)); listas.remove(n); guardarListas(); } catch (Exception e) {}
                    // conservar la posición en el orden guardado
                    try { String s = prefs.getString("ordenListas", ""); if (s.length() > 0) { org.json.JSONArray a = new org.json.JSONArray(s); for (int i = 0; i < a.length(); i++) { if (a.optString(i).equals(n)) a.put(i, nn); } prefs.edit().putString("ordenListas", a.toString()).apply(); } } catch (Exception e) {}
                    construirNombresListas(); calcularPortadasListas(); adapter.notifyDataSetChanged(); actualizarHeaderLista();
                }
            }
        }).setNegativeButton("Cancelar", null).show();
    }
    private void borrarLista(final String n) {
        new AlertDialog.Builder(this).setMessage("¿Borrar la lista \"" + n + "\"?").setPositiveButton("Borrar", new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int w) { listas.remove(n); guardarListas(); construirNombresListas(); calcularPortadasListas(); adapter.notifyDataSetChanged(); actualizarHeaderLista(); }
        }).setNegativeButton("Cancelar", null).show();
    }

    private android.graphics.drawable.GradientDrawable circulo(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }
    // Toma color de la izquierda y de la derecha de la carátula (degradado horizontal, estilo Poweramp)
    private int[] coloresDe(Bitmap bmp) {
        try {
            Bitmap s = Bitmap.createScaledBitmap(bmp, 4, 4, true);
            long r1 = 0, g1 = 0, b1 = 0, r2 = 0, g2 = 0, b2 = 0; int n1 = 0, n2 = 0;
            for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
                int px = s.getPixel(x, y); int r = (px >> 16) & 255, g = (px >> 8) & 255, b = px & 255;
                if (x < 2) { r1 += r; g1 += g; b1 += b; n1++; } else { r2 += r; g2 += g; b2 += b; n2++; }
            }
            if (n1 == 0) n1 = 1; if (n2 == 0) n2 = 1;
            int c1 = oscurecer((int) (r1 / n1), (int) (g1 / n1), (int) (b1 / n1), 0.85f);
            int c2 = oscurecer((int) (r2 / n2), (int) (g2 / n2), (int) (b2 / n2), 0.85f);
            return new int[]{ c1, c2 };
        } catch (Exception e) { return new int[]{ 0xFF1a1a26, 0xFF06060a }; }
    }
    private int oscurecer(int r, int g, int b, float f) {
        return 0xFF000000 | ((int) (r * f) << 16) | ((int) (g * f) << 8) | (int) (b * f);
    }
    private Bitmap decodeEscalado(byte[] data, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int s = 1;
            while ((o.outWidth / s) > max || (o.outHeight / s) > max) s *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = s;
            o2.inPreferredConfig = Bitmap.Config.RGB_565;  // la mitad de memoria (las portadas no necesitan transparencia)
            return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
        } catch (Throwable e) {
            try {  // reintento si falla por memoria
                BitmapFactory.Options o3 = new BitmapFactory.Options();
                o3.inSampleSize = 4; o3.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeByteArray(data, 0, data.length, o3);
            } catch (Throwable e2) { return null; }
        }
    }
    // Desenfoque suave estilo Poweramp: reduce la carátula a un tamaño pequeño y le aplica
    // un box blur de 2 pasadas (horizontal + vertical). Es liviano (imagen chica) y se ve cremoso.
    private Bitmap desenfocar(Bitmap src, int size, int radio) {
        try {
            Bitmap sm = Bitmap.createScaledBitmap(src, size, size, true);
            int w = sm.getWidth(), h = sm.getHeight();
            int[] a = new int[w * h]; sm.getPixels(a, 0, w, 0, 0, w, h);
            int[] b = new int[w * h];
            for (int pass = 0; pass < 2; pass++) {
                for (int y = 0; y < h; y++) { int off = y * w;
                    for (int x = 0; x < w; x++) { int r = 0, g = 0, bl = 0, cnt = 0;
                        for (int k = -radio; k <= radio; k++) { int xx = x + k; if (xx < 0) xx = 0; else if (xx >= w) xx = w - 1; int p = a[off + xx]; r += (p >> 16) & 0xff; g += (p >> 8) & 0xff; bl += p & 0xff; cnt++; }
                        b[off + x] = 0xff000000 | ((r / cnt) << 16) | ((g / cnt) << 8) | (bl / cnt); } }
                for (int x = 0; x < w; x++) {
                    for (int y = 0; y < h; y++) { int r = 0, g = 0, bl = 0, cnt = 0;
                        for (int k = -radio; k <= radio; k++) { int yy = y + k; if (yy < 0) yy = 0; else if (yy >= h) yy = h - 1; int p = b[yy * w + x]; r += (p >> 16) & 0xff; g += (p >> 8) & 0xff; bl += p & 0xff; cnt++; }
                        a[y * w + x] = 0xff000000 | ((r / cnt) << 16) | ((g / cnt) << 8) | (bl / cnt); } }
            }
            return Bitmap.createBitmap(a, w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) { return null; }
    }
    private int[] gradienteDe(Song s) {
        int h = ((s.title == null ? "" : s.title) + (s.artist == null ? "" : s.artist)).hashCode();
        int[][] pal = {
            { 0xFF1E6E5A, 0xFF06121A }, { 0xFF6E1E5A, 0xFF190712 }, { 0xFF1E3A6E, 0xFF06101A },
            { 0xFF6E4A1E, 0xFF191207 }, { 0xFF3A1E6E, 0xFF0C0719 }, { 0xFF1E6E3A, 0xFF06190C }
        };
        return pal[Math.abs(h) % pal.length];
    }
    private void pintarPlay(boolean playing) {
        btnPlay.setImageResource(playing ? R.drawable.ic_jfv_pause : R.drawable.ic_jfv_play);
        if (playing) tomarWake(); else liberarWake();
        aplicarEfectos();
    }
    // 0 = En orden (siguiente de la carpeta) | 1 = Aleatorio de la carpeta | 2 = Aleatorio de todo el USB
    private int modoAleat = 0;
    private void pintarShuffle() {
        btnShuffle.setText(modoAleat == 2 ? "Aleat. todo USB" : modoAleat == 1 ? "Aleat. carpeta" : "En orden");
        btnShuffle.setTextColor(modoAleat > 0 ? accent : 0xFFF4F4F8);
    }
    // Pone el modo pedido sin cortar la cancion que esta sonando
    private void ponerModoAleatorio(int modo) {
        Song actual = cancionActual();
        if (modo == 2) {
            ArrayList<Song> todo = new ArrayList<Song>();
            java.util.HashSet<String> vistos = new java.util.HashSet<String>();
            for (Carpeta c : carpetas) {
                if (c.esLista || c == carpetaBusqueda || c.songs == null) continue;
                for (Song s : c.songs) if (s.path != null && vistos.add(s.path)) todo.add(s);
            }
            if (!todo.isEmpty()) { songs.clear(); songs.addAll(todo); }
        } else if (modoAleat == 2 && actual != null) {
            // saliendo de "todo el USB": volver a la carpeta de la cancion que suena
            ArrayList<Song> carp = cancionesDeLaCarpetaDe(actual);
            songs.clear(); songs.addAll(carp);
        }
        modoAleat = modo;
        shuffle = modo > 0;
        construirOrden();
        if (actual != null && !songs.isEmpty()) {
            int ix = indiceEnLista(songs, actual);
            int p = order.indexOf(ix);
            if (p >= 0 && shuffle) { order.remove(p); order.add(0, ix); posEnOrden = 0; }   // la que suena queda primera, no se repite
            else posEnOrden = (p >= 0) ? p : 0;
        }
        pintarShuffle();
    }
    private void ciclarAleatorio() { ponerModoAleatorio((modoAleat + 1) % 3); }
    private void pintarRepeat() {
        btnRepeat.setText(repeat == 1 ? "Repite 1" : "Sigue");
        btnRepeat.setTextColor(repeat == 1 ? accent : 0xFFF4F4F8);
    }

    private String fmt(int ms) {
        int s = ms / 1000; int m = s / 60; int x = s % 60;
        return m + ":" + (x < 10 ? "0" : "") + x;
    }

    private class SongAdapter extends BaseAdapter {
        public int getCount() {
            if (modo == 0) { if (tab == 0) return carpetas.size(); if (tab == 1) return nombresListas.size(); return videos.size(); }
            return cancionesCarpeta.size();
        }
        public Object getItem(int i) { return null; }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 2; }
        public int getItemViewType(int i) { return (modo == 1 || (modo == 0 && tab == 2)) ? 1 : 0; }
        public View getView(int i, View convertView, ViewGroup parent) {
            int tipo = getItemViewType(i);
            View v = convertView;
            if (v == null || ((Integer) (v.getTag() == null ? -1 : v.getTag())) != tipo) {
                v = getLayoutInflater().inflate(tipo == 0 ? R.layout.row_folder : R.layout.row_song, parent, false);
                v.setTag(Integer.valueOf(tipo));
            }
            if (tipo == 0) {
                TextView nm = (TextView) v.findViewById(R.id.folName);
                TextView ct = (TextView) v.findViewById(R.id.folCount);
                ImageView th = (ImageView) v.findViewById(R.id.folThumb);
                android.graphics.Bitmap bmp;
                if (tab == 0) {
                    Carpeta c = carpetas.get(i);
                    nm.setText(c.name); ct.setText(c.songs.size() + " canciones");
                    synchronized (portadas) { bmp = portadas.get("c:" + c.name); }
                } else {
                    String n = nombresListas.get(i); int cnt = 0;
                    if (modoRadio) { Integer tt = listasRadioTotal.get(n); cnt = tt != null ? tt : 0; }
                    else try { cnt = listas.getJSONArray(n).length(); } catch (Exception e) {}
                    nm.setText((n.equals("Favoritas") ? "★ " : "") + n); ct.setText(cnt + " canciones");
                    synchronized (portadas) { bmp = portadas.get("l:" + n); }
                }
                if (bmp != null) th.setImageBitmap(bmp);
                else th.setImageDrawable(new ColorDrawable(0xFF262633));
            } else {
                TextView t = (TextView) v.findViewById(R.id.rowTitle);
                TextView a = (TextView) v.findViewById(R.id.rowArtist);
                TextView d = (TextView) v.findViewById(R.id.rowDur);
                if (modo == 0 && tab == 2) {
                    Song vid = videos.get(i);
                    t.setText(vid.title); a.setText("Video"); d.setText("");
                    t.setTextColor(0xFFF4F4F8);
                } else {
                    Song s = cancionesCarpeta.get(i);
                    t.setText(s.title); a.setText(s.artist != null && s.artist.length() > 0 ? s.artist : "");
                    d.setText(s.dur > 0 ? fmt(s.dur) : "");
                    t.setTextColor(rutaActualCache != null && rutaActualCache.equals(s.path) ? accent : 0xFFF4F4F8);
                }
            }
            return v;
        }
    }

    // Portada de una lista de canciones (primera con carátula)
    private android.graphics.Bitmap portadaDe(ArrayList<Song> lista) {
        int lim = Math.min(lista.size(), 8);
        for (int i = 0; i < lim; i++) {
            Song s = lista.get(i);
            byte[] d = null;
            synchronized (artCache) { if (artCache.containsKey(s.path)) d = artCache.get(s.path); }
            if (d == null) {
                try { MediaMetadataRetriever r = new MediaMetadataRetriever(); r.setDataSource(s.path); d = r.getEmbeddedPicture(); try { r.release(); } catch (Exception e) {} } catch (Exception e) {}
            }
            if (d != null) {
                android.graphics.Bitmap b = decodeEscalado(d, 160);  // miniatura chica y liviana (RGB_565)
                if (b != null) return b;
            }
        }
        return null;
    }
    private void calcularPortadasCarpetas() {
        new Thread(new Runnable() {
            public void run() {
                for (Carpeta c : carpetas) {
                    boolean ya; synchronized (portadas) { ya = portadas.containsKey("c:" + c.name); }
                    if (ya) continue;
                    android.graphics.Bitmap b = portadaDe(c.songs);
                    if (b != null) synchronized (portadas) { portadas.put("c:" + c.name, b); }
                }
                runOnUiThread(new Runnable() { public void run() { adapter.notifyDataSetChanged(); } });
            }
        }).start();
    }
    private void calcularPortadasListas() {
        new Thread(new Runnable() {
            public void run() {
                for (String n : nombresListas) {
                    boolean ya; synchronized (portadas) { ya = portadas.containsKey("l:" + n); }
                    if (ya) continue;
                    ArrayList<Song> arr = new ArrayList<Song>();
                    try { org.json.JSONArray a = listas.getJSONArray(n); for (int k = 0; k < a.length() && k < 8; k++) { Song s = songPorRuta(a.optString(k)); if (s != null) arr.add(s); } } catch (Exception e) {}
                    android.graphics.Bitmap b = portadaDe(arr);
                    if (b != null) synchronized (portadas) { portadas.put("l:" + n, b); }
                }
                runOnUiThread(new Runnable() { public void run() { adapter.notifyDataSetChanged(); } });
            }
        }).start();
    }

    private int videoPosGuardada = 0;
    private boolean videoEstabaReproduciendo = false;
    protected void onPause() {
        super.onPause();
        sondeoGen++;   // deja de preguntarle al radio mientras la app no se ve
        // Si hay un video reproduciéndose (ej. al poner reversa), guardar dónde va y pausarlo (para no reiniciarlo)
        try {
            View pv = findViewById(R.id.paneVideo);
            if (pv != null && pv.getVisibility() == View.VISIBLE && videoView != null && videoView.isPlaying()) {
                videoPosGuardada = videoView.getCurrentPosition();
                videoEstabaReproduciendo = true;
                videoView.pause();
            }
        } catch (Exception e) {}
    }
    protected void onResume() {
        super.onResume();
        activo = this;
        if (modoControl) {   // al volver a la app: reconectar con el radio solo
            if (modoRadio && radioEnLinea) iniciarSondeoRadio();
            else { ultimoIntentoRadio = 0; handler.postDelayed(new Runnable(){ public void run(){ intentarConectarRadio(); } }, 600); }
        }
        // Registrar teclas del volante SIN pedir prioridad de audio (para no quitar el mute al volver de la cámara)
        try { if (mbCn != null) am.registerMediaButtonEventReceiver(mbCn); } catch (Exception e) {}
        // Reanudar el video donde iba (al quitar la reversa), sin reiniciarlo
        try {
            View pv = findViewById(R.id.paneVideo);
            if (videoEstabaReproduciendo && pv != null && pv.getVisibility() == View.VISIBLE && videoView != null) {
                if (videoPosGuardada > 0) videoView.seekTo(videoPosGuardada);
                videoView.start();
            }
            videoEstabaReproduciendo = false;
        } catch (Exception e) {}
    }
    protected void onDestroy() {
        super.onDestroy();
        detenerAnalizador();
        try { handler.removeCallbacks(vigilaControl); } catch (Exception e) {}
        handler.removeCallbacks(actualizador);
        try { if (usbReceiver != null) unregisterReceiver(usbReceiver); } catch (Exception e) {}
        try { if (netReceiver != null) unregisterReceiver(netReceiver); } catch (Exception e) {}
        try { if (volObserver != null) getContentResolver().unregisterContentObserver(volObserver); } catch (Exception e) {}
        try { if (visualizer != null) { try { visualizer.setEnabled(false); } catch (Exception e) {} visualizer.release(); } } catch (Exception e) {}
        try { if (vizBg != null) vizBg.parar(); } catch (Exception e) {}
        try { if (particles != null) particles.parar(); } catch (Exception e) {}
        try { if (mbCn != null) am.unregisterMediaButtonEventReceiver(mbCn); } catch (Exception e) {}
        try { if (servidor != null) servidor.detener(); } catch (Exception e) {}
        soltarCandadosWifi();
        try { if (videoView != null) videoView.stopPlayback(); } catch (Exception e) {}
        if (activo == this) activo = null;
        liberarWake();
        try { if (eq != null) eq.release(); } catch (Exception e) {}
        try { if (mp != null) mp.release(); } catch (Exception e) {}
        eq = null; mp = null;
    }

    // El sistema avisa que anda bajo de memoria: soltamos las carátulas guardadas para no cerrarnos
    public void onTrimMemory(int level) {
        try { super.onTrimMemory(level); } catch (Exception e) {}
        // Solo en emergencia REAL (app oculta y por cerrarse) soltamos las carátulas grandes.
        // NO borramos las miniaturas de carpetas para que no desaparezcan al bajar una carátula.
        if (level >= TRIM_MEMORY_COMPLETE) {
            try { artCache.clear(); } catch (Exception e) {}
        }
    }
    public void onLowMemory() {
        try { super.onLowMemory(); } catch (Exception e) {}
        try { artCache.clear(); } catch (Exception e) {}
        synchronized (portadas) { try { portadas.clear(); } catch (Exception e) {} }
    }
}
