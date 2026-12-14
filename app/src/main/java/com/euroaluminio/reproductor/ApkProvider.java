package com.euroaluminio.reproductor;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

// Le entrega al instalador de Android el APK descargado (Android 7+ no acepta file://).
// Solo sirve archivos .apk de la carpeta cache de la app.
public class ApkProvider extends ContentProvider {
    public static final String AUTORIDAD = "com.euroaluminio.reproductor.apk";

    public boolean onCreate() { return true; }

    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String nombre = uri.getLastPathSegment();
        if (nombre == null || !nombre.toLowerCase().endsWith(".apk") || nombre.indexOf('/') >= 0 || nombre.indexOf("..") >= 0)
            throw new FileNotFoundException("no permitido");
        File f = new File(getContext().getCacheDir(), nombre);
        if (!f.exists()) throw new FileNotFoundException(nombre);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    public String getType(Uri uri) { return "application/vnd.android.package-archive"; }
    public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    public Uri insert(Uri u, ContentValues v) { return null; }
    public int delete(Uri u, String s, String[] a) { return 0; }
    public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
