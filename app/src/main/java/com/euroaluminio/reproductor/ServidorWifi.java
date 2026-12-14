package com.euroaluminio.reproductor;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

// Servidor web muy simple para recibir canciones desde el celular por WiFi.
// El celular abre http://IP:8080 , elige archivos y se suben a la carpeta "Descarga".
public class ServidorWifi {

    public interface Callback { void archivoRecibido(String nombre); java.io.File carpetaDestino(String nombre); java.io.File carpetaElegida(String nombreCarpeta); }
    // Control remoto desde el celular (pagina + API JSON + caratula)
    public interface Control { String api(String ruta); byte[] caratula(); String paginaControl(); String apiPost(String ruta, String cuerpo); }
    private volatile Control control;
    // la app instalada (para pasarla a los celulares por QR) y su nombre al descargarla
    public static volatile File apkPropio = null;
    public static volatile String nombreApk = "ReproductorJFV.apk";
    public void setControl(Control c) { this.control = c; }

    private final Callback cb;
    private ServerSocket server;
    private volatile boolean corriendo = false;
    public final int puerto = 8080;

    public ServidorWifi(Callback cb) { this.cb = cb; }

    public void iniciar() throws Exception {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(puerto));
        corriendo = true;
        new Thread(new Runnable() { public void run() { bucle(); } }).start();
    }

    public void detener() {
        corriendo = false;
        try { if (server != null) server.close(); } catch (Exception e) {}
    }

    public boolean activo() { return corriendo; }

    private void bucle() {
        while (corriendo) {
            try {
                final Socket s = server.accept();
                new Thread(new Runnable() { public void run() { atender(s); } }).start();
            } catch (Exception e) { if (!corriendo) break; }
        }
    }

    private void atender(Socket s) {
        try {
            s.setSoTimeout(300000);   // 5 min: los videos grandes por WiFi tardan
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String linea = leerLinea(in);
            if (linea == null) { s.close(); return; }
            String[] partes = linea.split(" ");
            String metodo = partes.length > 0 ? partes[0] : "";
            String ruta = partes.length > 1 ? partes[1] : "/";

            long contentLength = 0;
            String agente = "";
            String l;
            while ((l = leerLinea(in)) != null && l.length() > 0) {
                int c = l.indexOf(':');
                if (c > 0) {
                    String k = l.substring(0, c).trim().toLowerCase();
                    String v = l.substring(c + 1).trim();
                    if (k.equals("content-length")) { try { contentLength = Long.parseLong(v); } catch (Exception e) {} }
                    if (k.equals("user-agent")) agente = v.toLowerCase();
                }
            }

            if (ruta.startsWith("/app.apk")) {
                // el celular descarga la app desde el radio (QR "Instalar app")
                File f = apkPropio;
                if (f == null || !f.exists()) { responder(out, "404 Not Found", "text/plain; charset=utf-8", "La app no está disponible"); out.flush(); s.close(); return; }
                String cab = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\nContent-Length: " + f.length()
                    + "\r\nContent-Disposition: attachment; filename=\"" + nombreApk + "\"\r\nConnection: close\r\n\r\n";
                out.write(cab.getBytes("UTF-8"));
                java.io.FileInputStream fi = new java.io.FileInputStream(f);
                byte[] b = new byte[65536]; int n;
                try { while ((n = fi.read(b)) > 0) out.write(b, 0, n); } finally { try { fi.close(); } catch (Exception e) {} }
                out.flush(); s.close(); return;
            }
            if (ruta.startsWith("/instalar")) {
                // iPhone / iPad / Mac no instalan APK: van directo al control normal
                boolean apple = agente.indexOf("iphone") >= 0 || agente.indexOf("ipad") >= 0 || agente.indexOf("macintosh") >= 0;
                if (apple) { out.write("HTTP/1.1 302 Found\r\nLocation: /\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes("UTF-8")); out.flush(); s.close(); return; }
                responder(out, "200 OK", "text/html; charset=utf-8", paginaInstalar());
                out.flush(); s.close(); return;
            }
            if (metodo.equals("POST") && ruta.startsWith("/subir")) {
                String nombre = "cancion.mp3";
                int q = ruta.indexOf("nombre=");
                if (q >= 0) { int fq = ruta.indexOf('&', q); nombre = urldecode(fq > 0 ? ruta.substring(q + 7, fq) : ruta.substring(q + 7)); }
                // carpeta elegida en el celular (opcional): si viene, la musica va ahi en vez de Descarga
                String carpetaPedida = null;
                int qc = ruta.indexOf("carpeta=");
                if (qc >= 0) { int fc = ruta.indexOf('&', qc); carpetaPedida = urldecode(fc > 0 ? ruta.substring(qc + 8, fc) : ruta.substring(qc + 8)).trim(); if (carpetaPedida.length() == 0) carpetaPedida = null; }
                nombre = limpiarNombreArchivo(nombre);
                boolean ok = false;
                String err = "";
                try {
                    File dir = resolverDir(nombre, carpetaPedida);
                    if (dir != null && !dir.exists()) dir.mkdirs();
                    if (dir == null) { responder(out, "500 Error", "text/plain; charset=utf-8", "No hay memoria USB detectada"); out.flush(); s.close(); return; }
                    File dest = new File(dir, nombre);
                    boolean reemplazar = "1".equals(param(ruta, "reemplazar"));
                    if (dest.exists() && dest.length() > 0 && !reemplazar) {
                        // ya esta y no pidio reemplazar: se descarta lo que llega y se avisa
                        byte[] tir = new byte[65536]; long f2 = contentLength; int n2;
                        try { while (f2 > 0 && (n2 = in.read(tir, 0, (int) Math.min(tir.length, f2))) > 0) f2 -= n2; } catch (Throwable t) {}
                        responder(out, "409 Conflict", "text/plain; charset=utf-8", "YA EXISTE");
                        out.flush(); try { s.close(); } catch (Exception e) {} return;
                    }
                    // ¿cabe en la memoria?
                    try {
                        long libre = dir.getUsableSpace();
                        if (libre > 0 && contentLength > 0 && libre < contentLength + 1024 * 1024) {
                            descartar(in, contentLength);
                            responder(out, "507 Lleno", "text/plain; charset=utf-8", "ERROR: la memoria USB está llena (quedan " + (libre / (1024 * 1024)) + " MB y la canción pesa " + Math.max(1, contentLength / (1024 * 1024)) + " MB)");
                            out.flush(); try { s.close(); } catch (Exception e) {} return;
                        }
                    } catch (Throwable t) {}
                    File tmp = new File(dir, nombre + ".subiendo");   // se escribe aparte; si se corta, la vieja no se pierde
                    FileOutputStream fos = null;
                    try { fos = new FileOutputStream(tmp); }
                    catch (Throwable t1) {
                        // algunas memorias USB del radio no aceptan acentos ni ñ en el nombre: se intenta sin ellos
                        String sin = sinAcentos(nombre);
                        if (!sin.equals(nombre)) {
                            try { nombre = sin; dest = new File(dir, nombre); tmp = new File(dir, nombre + ".subiendo");
                                  if (dest.exists() && dest.length() > 0 && !reemplazar) { descartar(in, contentLength); responder(out, "409 Conflict", "text/plain; charset=utf-8", "YA EXISTE"); out.flush(); try { s.close(); } catch (Exception e) {} return; }
                                  fos = new FileOutputStream(tmp); } catch (Throwable t2) { fos = null; }
                        }
                        if (fos == null) {
                            descartar(in, contentLength);
                            boolean soloLectura = !dir.canWrite();
                            responder(out, "500 Error", "text/plain; charset=utf-8", soloLectura
                                ? "ERROR: la memoria USB no deja escribir (está de solo lectura o se desconectó)"
                                : "ERROR: la memoria USB no aceptó el nombre del archivo (" + t1.getMessage() + ")");
                            out.flush(); try { s.close(); } catch (Exception e) {} return;
                        }
                    }
                    byte[] buf = new byte[65536];
                    long falta = contentLength; int n; boolean completo = true;
                    try {
                        while (falta > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, falta))) > 0) {
                            fos.write(buf, 0, n); falta -= n;
                        }
                        fos.flush();
                    } catch (Throwable wt) {
                        completo = false;
                        String m = "" + wt;
                        if (m.indexOf("ENOSPC") >= 0 || m.toLowerCase().indexOf("no space") >= 0) err = "la memoria USB se llenó";
                        else if (m.indexOf("Timeout") >= 0 || m.indexOf("timed out") >= 0) err = "el celular dejó de enviar (WiFi débil o pantalla apagada)";
                        else if (m.indexOf("EIO") >= 0) err = "la memoria USB dio error al escribir (revísala o cámbiala)";
                        else err = "se cortó la conexión WiFi a mitad (" + m + ")";
                    }
                    try { fos.close(); } catch (Exception e) {}
                    if (completo && falta <= 0) {
                        if (dest.exists()) dest.delete();
                        if (!tmp.renameTo(dest)) { completo = false; err = "No se pudo guardar"; }
                    }
                    if (!(completo && falta <= 0)) { try { tmp.delete(); } catch (Exception e) {} }
                    if (completo && falta <= 0) { ok = true; if (cb != null) cb.archivoRecibido(nombre);
                        String ruta2 = dir.getAbsolutePath();
                        String low2 = ruta2.toLowerCase();
                        boolean enUsb = low2.indexOf("emulated") < 0 && !low2.startsWith("/sdcard") && low2.indexOf("/data/") < 0;
                        responder(out, "200 OK", "text/plain; charset=utf-8", (enUsb ? "OK en USB: " : "OJO: guardado en memoria INTERNA (no se detectó USB): ") + ruta2 + "/" + nombre);
                        out.flush(); try { s.close(); } catch (Exception e) {} return;
                    }
                    else { try { tmp.delete(); } catch (Exception e) {}   // borrar archivo a medias
                        if (err.length() == 0) err = "Se cortó la subida: llegó incompleta (" + (contentLength - falta) / 1024 + " de " + contentLength / 1024 + " KB)"; }
                } catch (Throwable t) { ok = false; err = "" + t; try { descartar(in, contentLength); } catch (Throwable t3) {} }
                responder(out, ok ? "200 OK" : "500 Error", "text/plain; charset=utf-8", ok ? "OK" : ("ERROR: " + err));
            } else if (ruta.startsWith("/existe")) {
                // el celular pregunta antes de subir: ¿ya esta esa cancion en esa carpeta?
                String nom = limpiarNombreArchivo(param(ruta, "nombre"));
                File dir = resolverDir(nom, param(ruta, "carpeta"));
                File f = (dir != null) ? new File(dir, nom) : null;
                boolean hay = f != null && f.exists() && f.length() > 0;
                responder(out, "200 OK", "application/json; charset=utf-8", "{\"existe\":" + hay + ",\"tam\":" + (hay ? f.length() : 0) + ",\"usb\":" + (dir != null) + "}");
            } else if (metodo.equals("POST") && ruta.startsWith("/api/") && control != null) {
                // el celular manda datos (sincronizar listas): se lee el cuerpo completo
                int len = (int) Math.max(0, Math.min(contentLength, 8L * 1024 * 1024));
                byte[] b = new byte[len]; int lei = 0, n;
                while (lei < len && (n = in.read(b, lei, len - lei)) > 0) lei += n;
                String json;
                try { json = control.apiPost(ruta, new String(b, 0, lei, "UTF-8")); } catch (Throwable t) { json = "{\"ok\":false,\"error\":\"" + String.valueOf(t).replace("\"", "'") + "\"}"; }
                if (json == null) json = "{}";
                responder(out, "200 OK", "application/json; charset=utf-8", json);
            } else if (ruta.startsWith("/api/") && control != null) {
                String json;
                try { json = control.api(ruta); } catch (Throwable t) { json = "{\"error\":\"" + t + "\"}"; }
                if (json == null) json = "{}";
                responder(out, "200 OK", "application/json; charset=utf-8", json);
            } else if (ruta.startsWith("/caratula") && control != null) {
                byte[] img = null;
                try { img = control.caratula(); } catch (Throwable t) {}
                if (img != null) responderBytes(out, "200 OK", "image/jpeg", img);
                else responder(out, "404 Not Found", "text/plain", "sin caratula");
            } else if (control == null) {
                responder(out, "200 OK", "text/html; charset=utf-8", paginaHtml());
            } else {
                String pag = null;
                try { pag = control.paginaControl(); } catch (Throwable t) {}
                responder(out, "200 OK", "text/html; charset=utf-8", pag != null ? pag : paginaHtml());
            }
            out.flush();
            s.close();
        } catch (Exception e) { try { s.close(); } catch (Exception e2) {} }
    }

    private String leerLinea(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c; boolean algo = false;
        while ((c = in.read()) != -1) {
            algo = true;
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        if (!algo && sb.length() == 0) return null;
        return sb.toString();
    }

    private void responder(OutputStream out, String estado, String tipo, String cuerpo) throws Exception {
        byte[] b = cuerpo.getBytes("UTF-8");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(estado).append("\r\n");
        h.append("Content-Type: ").append(tipo).append("\r\n");
        h.append("Content-Length: ").append(b.length).append("\r\n");
        h.append("Connection: close\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.write(b);
    }

    private void responderBytes(OutputStream out, String estado, String tipo, byte[] b) throws Exception {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(estado).append("\r\n");
        h.append("Content-Type: ").append(tipo).append("\r\n");
        h.append("Content-Length: ").append(b.length).append("\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.write(b);
    }

    // lee y bota lo que falta del archivo: asi el celular recibe el motivo del error en vez de "error de conexion"
    private void descartar(InputStream in, long falta) {
        try { byte[] b = new byte[65536]; int n; while (falta > 0 && (n = in.read(b, 0, (int) Math.min(b.length, falta))) > 0) falta -= n; } catch (Throwable t) {}
    }
    private static String sinAcentos(String n) {
        try {
            String r = java.text.Normalizer.normalize(n, java.text.Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < r.length(); i++) { char c = r.charAt(i); b.append(c < 128 ? c : '_'); }
            return b.toString();
        } catch (Throwable t) { return n; }
    }
    private String param(String ruta, String k) {
        int q = ruta.indexOf("?"); if (q < 0) return null;
        String[] ps = ruta.substring(q + 1).split("&");
        for (String p : ps) { int e = p.indexOf('='); if (e > 0 && p.substring(0, e).equals(k)) return urldecode(p.substring(e + 1)); }
        return null;
    }
    // carpeta donde va un archivo: la que escogio el usuario (solo canciones) o la de siempre segun el tipo
    private File resolverDir(String nombre, String carpetaPedida) {
        File dir = null;
        String ext = nombre.toLowerCase(java.util.Locale.US);
        boolean esMusica = ext.endsWith(".mp3") || ext.endsWith(".m4a") || ext.endsWith(".aac") || ext.endsWith(".ogg")
            || ext.endsWith(".wav") || ext.endsWith(".flac") || ext.endsWith(".wma") || ext.endsWith(".opus") || ext.endsWith(".amr");
        try { if (cb != null && carpetaPedida != null && carpetaPedida.trim().length() > 0 && esMusica) dir = cb.carpetaElegida(carpetaPedida.trim()); } catch (Throwable t) {}
        try { if (dir == null && cb != null) dir = cb.carpetaDestino(nombre); } catch (Throwable t) {}
        return dir;
    }
    private String paginaInstalar() {
        long mb = 0; try { if (apkPropio != null) mb = Math.max(1, apkPropio.length() / (1024 * 1024)); } catch (Exception e) {}
        return "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>Instalar Sonido JFV</title><style>body{margin:0;background:#0b0b10;color:#f4f4f8;font-family:sans-serif;text-align:center;padding:28px 20px}"
            + "h1{font-size:22px;margin:10px 0 6px}p{color:#9a9aa8;font-size:15px;line-height:1.45}"
            + "a.b{display:block;margin:18px auto;max-width:360px;padding:18px;border-radius:16px;font-weight:bold;font-size:18px;text-decoration:none}"
            + ".p{background:#FFB020;color:#111}.s{background:#1c1c26;color:#FFB020;border:1px solid #FFB02066}ol{text-align:left;max-width:360px;margin:16px auto;color:#b8b8c6;font-size:14px;line-height:1.6}</style></head><body>"
            + "<h1>Sonido JFV en tu celular</h1><p>Instala la app una sola vez. Después, cada vez que la abras con el radio en el mismo WiFi, se conecta sola.</p>"
            + "<a class='b p' href='/app.apk'>Descargar la app (Android, " + mb + " MB)</a>"
            + "<ol><li>Toca Descargar y luego Abrir.</li><li>Si Android lo pide, permite instalar desde esta fuente.</li><li>Toca Instalar y abre la app.</li></ol>"
            + "<a class='b s' href='/'>Usar el control sin instalar</a></body></html>";
    }
    private String urldecode(String s) {
        try { return java.net.URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    // Quita caracteres peligrosos del nombre (evita salir de la carpeta)
    private String limpiarNombreArchivo(String n) {
        if (n == null) return "cancion.mp3";
        n = n.replace("\\", "/");
        int barra = n.lastIndexOf('/');
        if (barra >= 0) n = n.substring(barra + 1);
        // Separar extensión
        String ext = "";
        int dot = n.lastIndexOf('.');
        if (dot > 0 && (n.length() - dot) <= 5) { ext = n.substring(dot); n = n.substring(0, dot); }
        // Quitar emojis y símbolos que el USB (FAT32) no acepta. Dejar letras (con acentos), números, espacio y . - _ ( ) [ ]
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '.' || c == '-' || c == '_' || c == '(' || c == ')' || c == '[' || c == ']' || c == '&' || c == '\'') b.append(c);
            // todo lo demás (emojis, notas musicales, :, *, ?, etc.) se descarta
        }
        n = b.toString().replaceAll("\\s+", " ").trim();
        ext = ext.replaceAll("[^A-Za-z0-9.]", "");
        if (n.length() == 0) n = "archivo";
        return n + ext;
    }

    private String paginaHtml() {
        return "<!DOCTYPE html><html lang='es'><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no'>"
            + "<title>Enviar al radio</title><style>"
            + "*{box-sizing:border-box;font-family:Arial,Helvetica,sans-serif}"
            + "html,body{touch-action:pan-y}body{margin:0;background:#0d0d12;color:#f4f4f8;padding:22px}"
            + "h1{font-size:22px;margin:0 0 4px}p{color:#9a9aa8;margin:0 0 14px;font-size:14px}"
            + ".btn{display:block;width:100%;background:#FFB020;color:#1a1a1a;border:none;border-radius:14px;"
            + "padding:18px;font-size:18px;font-weight:800;margin:10px 0;cursor:pointer}"
            + ".card{background:#1c1c26;border-radius:14px;padding:16px;margin-top:14px}"
            + ".fila{padding:10px 0;border-bottom:1px solid #2a2a36;font-size:14px}"
            + ".ok{color:#4ecb7a}.err{color:#ff6b6b}.prog{color:#7fb0ff}"
            + "label{display:block;color:#FFB020;font-size:13px;font-weight:bold;margin:6px 0}"
            + "select,input[type=text]{width:100%;padding:14px;border-radius:12px;border:1px solid #2a2a36;background:#0b0b10;color:#fff;font-size:16px}"
            + "#nueva{margin-top:8px;display:none}"
            + "</style></head><body>"
            + "<a href='/' style='color:#FFB020;text-decoration:none;font-size:15px'>&larr; Control del radio</a>"
            + "<h1 style='margin-top:12px'>Enviar al radio</h1>"
            + "<p>Las canciones van a Descarga, o escoge otra carpeta. Videos (MP4) &rarr; carpeta Videos. APK y otros archivos &rarr; carpeta Archivos. Todo en la memoria USB.</p>"
            + "<div class='card'><label>CARPETA PARA LAS CANCIONES</label>"
            + "<select id='dest'><option value=''>Descarga (por defecto)</option></select>"
            + "<input id='nueva' type='text' placeholder='Nombre de la carpeta nueva (ej: Bachata 2026)' maxlength='60'></div>"
            + "<input id='f' type='file' accept='*/*' multiple style='display:none'>"
            + "<button class='btn' onclick=\"document.getElementById('f').click()\">+ Elegir archivos (musica, video, APK...)</button>"
            + "<div id='lista' class='card' style='display:none'></div>"
            + "<script>"
            + "var f=document.getElementById('f'),lista=document.getElementById('lista'),dest=document.getElementById('dest'),nueva=document.getElementById('nueva');"
            + "var cola=[],subiendo=false;"
            + "function opt(v,t){var o=document.createElement('option');o.value=v;o.textContent=t;dest.appendChild(o);return o;}"
            + "var xr=new XMLHttpRequest();xr.open('GET','/api/destinos');xr.onload=function(){var arr=[];try{arr=JSON.parse(xr.responseText)}catch(e){}"
            + "var vistos={};for(var i=0;i<arr.length;i++){var n=arr[i].n;if(!n||vistos[n.toLowerCase()]||n.toLowerCase()=='descarga')continue;vistos[n.toLowerCase()]=1;opt(n,n);}"
            + "opt('__nueva__','+ Crear carpeta nueva...');"
            + "dest.value='';};"
            + "xr.onerror=function(){opt('__nueva__','+ Crear carpeta nueva...');};xr.send();"
            + "dest.onchange=function(){nueva.style.display=dest.value=='__nueva__'?'block':'none';if(dest.value=='__nueva__')nueva.focus();};"
            + "function carpetaActual(){if(dest.value=='__nueva__'){var n=nueva.value.replace(/[\\\\\\/:*?\"<>|]/g,'').trim();return n;}return dest.value;}"
            + "f.onchange=function(){var fs=f.files;if(!fs.length)return;"
            + "if(dest.value=='__nueva__'&&!carpetaActual()){alert('Escribe el nombre de la carpeta nueva');f.value='';nueva.focus();return;}"
            + "var c=carpetaActual();"
            + "lista.style.display='block';"
            + "for(var k=0;k<fs.length;k++){var file=fs[k];var row=document.createElement('div');row.className='fila prog';row.textContent='En espera: '+file.name+(c?' -> '+c:'');lista.appendChild(row);cola.push({file:file,row:row,carpeta:c});}"
            + "f.value='';procesar();};"
            + "function procesar(){if(subiendo||!cola.length)return;subiendo=true;var it=cola.shift();var file=it.file,row=it.row;"
            + "row.className='fila prog';row.textContent='Enviando: '+file.name+' ...';"
            + "var xhr=new XMLHttpRequest();xhr.open('POST','/subir?nombre='+encodeURIComponent(file.name)+(it.carpeta?'&carpeta='+encodeURIComponent(it.carpeta):''));"
            + "xhr.upload.onprogress=function(e){if(e.lengthComputable){var p=Math.round(e.loaded/e.total*100);row.textContent='Enviando: '+file.name+' '+p+'%';}};"
            + "xhr.onload=function(){if(xhr.status==200){row.className='fila ok';row.textContent=(xhr.responseText||'OK')+' - '+file.name;}else{row.className='fila err';row.textContent=(xhr.responseText||'Error')+' : '+file.name;}subiendo=false;procesar();};"
            + "xhr.onerror=function(){row.className='fila err';row.textContent='Error de conexion: '+file.name;subiendo=false;procesar();};"
            + "xhr.send(file);}"
            + "</script></body></html>";
    }
}
