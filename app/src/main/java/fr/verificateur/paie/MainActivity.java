package fr.verificateur.paie;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Vérificateur de fiche de paie.
 * La page de contrôle est intégrée à l'APK (dossier assets) et s'affiche dans une WebView.
 * Les photos sont lues sur le téléphone par ML Kit (modèle intégré) ; l'application n'a pas
 * la permission Internet : rien ne peut être envoyé.
 */
public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1;
    private static final int REQ_PICK = 2;
    private static final String HOME = "https://appassets.androidplatform.net/assets/index.html";

    private WebView web;
    private Uri cameraUri;
    private TextRecognizer recognizer;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean pageReady = false;   // la page peut se recharger si Android a fermé l'appli pendant la photo
    private String pendingJs = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) cameraUri = savedInstanceState.getParcelable("cameraUri");

        web = new WebView(this);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse r = loader.shouldInterceptRequest(request.getUrl());
                if (r != null) return r;
                // Tout ce qui n'est pas intégré à l'application est bloqué
                return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                if (pendingJs != null) {
                    view.evaluateJavascript(pendingJs, null);
                    pendingJs = null;
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                // Liens externes (urssaf.fr…) : ouverts dans le navigateur du téléphone
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidPaie");
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        web.loadUrl(HOME);
        if (savedInstanceState == null) handleIncoming(getIntent());
    }

    /** Bulletin envoyé à l'application depuis un autre (Partager, Ouvrir avec) : PDF ou photo. */
    private void handleIncoming(Intent it) {
        if (it == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(it.getAction())) {
            Uri u = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_VIEW.equals(it.getAction()) && it.getData() != null) {
            uris.add(it.getData());
        }
        if (!uris.isEmpty()) recognize(uris);
    }

    /** Fonctions appelées par la page (boutons « Prendre une photo » et « Choisir des photos »). */
    private class Bridge {
        @JavascriptInterface
        public void takePhoto() {
            runOnUiThread(MainActivity.this::openCamera);
        }

        @JavascriptInterface
        public void pickPhotos() {
            runOnUiThread(MainActivity.this::openFiles);
        }

        @JavascriptInterface
        public void pickFiles() {
            runOnUiThread(MainActivity.this::openFiles);
        }
    }

    private void openCamera() {
        try {
            File dir = new File(getCacheDir(), "photos");
            if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("dossier");
            File f = new File(dir, "bulletin-" + System.currentTimeMillis() + ".jpg");
            cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".photos", f);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_CAMERA);
        } catch (Exception e) {
            status("Impossible d'ouvrir l'appareil photo. Utilisez « Joindre un PDF ou des photos ».");
        }
    }

    /** Pièce jointe : un PDF (le meilleur cas) ou des photos du bulletin. */
    private void openFiles() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*"});
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(i, "Bulletin de paie (PDF ou photos)"), REQ_PICK);
        } catch (Exception e) {
            status("Impossible d'ouvrir le sélecteur de fichiers.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) {
            status("Aucun fichier choisi.");
            return;
        }
        List<Uri> uris = new ArrayList<>();
        if (requestCode == REQ_CAMERA && cameraUri != null) {
            uris.add(cameraUri);
        } else if (requestCode == REQ_PICK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
        }
        if (uris.isEmpty()) {
            status("Aucun fichier choisi.");
            return;
        }
        recognize(uris);
    }

    /** Lit chaque photo ou page de PDF avec ML Kit et transmet les morceaux de texte, avec leur position, à la page. */
    private void recognize(final List<Uri> uris) {
        worker.execute(() -> {
            JSONArray pages = new JSONArray();
            for (int n = 0; n < uris.size(); n++) {
                Uri uri = uris.get(n);
                status("Lecture du document " + (n + 1) + " sur " + uris.size() + "…");
                try {
                    if (isPdf(uri)) readPdf(uri, pages);
                    else pages.put(readImage(InputImage.fromFilePath(this, uri))); // tient compte de l'orientation
                } catch (SecurityException e) {
                    status("Ce PDF est protégé par un mot de passe : enregistrez-le sans protection.");
                } catch (Exception e) {
                    status("Le document " + (n + 1) + " n'a pas pu être lu.");
                }
            }
            deleteCameraFiles();
            final String js = "window.onNativeOcr(" + pages.toString() + ")";
            runOnUiThread(() -> {
                if (pageReady) web.evaluateJavascript(js, null);
                else pendingJs = js;
            });
        });
    }

    private JSONObject readImage(InputImage image) throws Exception {
        Text result = Tasks.await(recognizer.process(image));
        JSONArray lines = new JSONArray();
        for (Text.TextBlock block : result.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                Rect r = line.getBoundingBox();
                if (r == null) continue;
                JSONObject o = new JSONObject();
                o.put("t", line.getText());
                o.put("x0", r.left);
                o.put("y0", r.top);
                o.put("x1", r.right);
                o.put("y1", r.bottom);
                o.put("a", (double) line.getAngle());
                lines.put(o);
            }
        }
        JSONObject page = new JSONObject();
        page.put("lines", lines);
        return page;
    }

    private boolean isPdf(Uri uri) {
        String type = getContentResolver().getType(uri);
        if (type != null && type.toLowerCase().contains("pdf")) return true;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                return name != null && name.toLowerCase().endsWith(".pdf");
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return false;
    }

    /** Dessine chaque page du PDF (4 pages au plus) puis la lit comme une image nette : aucune bibliothèque en plus. */
    private void readPdf(Uri uri, JSONArray pages) throws Exception {
        File dir = new File(getCacheDir(), "photos");
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("dossier");
        File tmp = new File(dir, "import-" + System.nanoTime() + ".pdf");
        try (InputStream in = getContentResolver().openInputStream(uri); FileOutputStream out = new FileOutputStream(tmp)) {
            if (in == null) throw new IllegalStateException("flux");
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        }
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(pfd)) {
            int count = Math.min(renderer.getPageCount(), 4);
            for (int k = 0; k < count; k++) {
                status("Lecture de la page " + (k + 1) + " sur " + count + " du PDF…");
                try (PdfRenderer.Page page = renderer.openPage(k)) {
                    float scale = 2000f / page.getWidth();
                    Bitmap bmp = Bitmap.createBitmap(Math.round(page.getWidth() * scale), Math.round(page.getHeight() * scale), Bitmap.Config.ARGB_8888);
                    try {
                        bmp.eraseColor(Color.WHITE);
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        pages.put(readImage(InputImage.fromBitmap(bmp, 0)));
                    } finally {
                        bmp.recycle();
                    }
                }
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private void deleteCameraFiles() {
        File dir = new File(getCacheDir(), "photos");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private void status(final String message) {
        final String js = "window.onNativeOcrStatus && window.onNativeOcrStatus(" + JSONObject.quote(message) + ")";
        runOnUiThread(() -> {
            if (pageReady) web.evaluateJavascript(js, null);
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (cameraUri != null) outState.putParcelable("cameraUri", cameraUri);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        if (recognizer != null) recognizer.close();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
