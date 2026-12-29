package com.adi.brassbox;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The screen is a WebView showing assets/index.html, where the image processing lives.
 * This is the "Antique looks" screen. The class does what a web page cannot do alone
 * on Android: read the photo you just took, open the gallery, and save the result.
 */
public class MainActivity extends Activity {
    private static final int GALLERY = 2;

    private ValueCallback<Uri[]> waiting;   // the page is waiting for files

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF0B110E);
        getWindow().setNavigationBarColor(0xFF0B110E);

        WebView web = new WebView(this);
        web.setBackgroundColor(0xFF17261F);
        web.getSettings().setJavaScriptEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");

        // Called when the page taps a file input.
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (waiting != null) waiting.onReceiveValue(null);
                waiting = callback;
                try {
                    openGallery(params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                } catch (Exception e) {
                    waiting.onReceiveValue(null);
                    waiting = null;
                    Toast.makeText(MainActivity.this, "Could not open that", Toast.LENGTH_LONG).show();
                }
                return true;
            }
        });

        web.loadDataWithBaseURL("https://app.local/", readAsset("index.html"),
                "text/html", "utf-8", null);
        setContentView(web);
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "Could not load the app.";
        }
    }

    /** Creates an empty entry in the phone's photo library. */
    private Uri newPhoto(String folder, String name) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put("relative_path", folder);
        return getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
    }

    private void openGallery(boolean many) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
        startActivityForResult(Intent.createChooser(intent, "Pick photos"), GALLERY);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        Uri[] files = null;
        if (result == RESULT_OK && data != null && data.getClipData() != null) {
            ClipData clip = data.getClipData();
            files = new Uri[clip.getItemCount()];
            for (int i = 0; i < files.length; i++) files[i] = clip.getItemAt(i).getUri();
        } else if (result == RESULT_OK && data != null && data.getData() != null) {
            files = new Uri[]{data.getData()};
        }
        if (waiting != null) waiting.onReceiveValue(files);
        waiting = null;
    }

    /** Functions the page can call as Android.something(). */
    private class Bridge {
        /** The photo just taken with the viewfinder, as base64, or "" if there is none. */
        @JavascriptInterface
        public String incoming() {
            Uri uri = getIntent().getData();
            if (uri == null) return "";
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void camera() {
            finish();
        }

        @JavascriptInterface
        public boolean save(String base64Jpeg, String name) {
            try {
                Uri uri = newPhoto("Pictures/Brassbox", name);
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(Base64.decode(base64Jpeg, Base64.DEFAULT));
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
