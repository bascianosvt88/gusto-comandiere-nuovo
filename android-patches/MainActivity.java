package it.gusto.comandiere;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
  private WebView web;
  private final ExecutorService printExecutor = Executors.newSingleThreadExecutor();
  private final ExecutorService paymentExecutor = Executors.newSingleThreadExecutor();
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private static final String POS_IP = "10.47.132.186";
  private static final int POS_PORT = 8081;
  private static final String TERMINAL_ID = "86270853";
  private static final String CASH_REGISTER_ID = "00000001";

  @Override public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setAllowFileAccess(true);
    web.addJavascriptInterface(new CleanterBridge(), "GustoCleanter");
    web.addJavascriptInterface(new NexiBridge(), "GustoNexi");
    web.setWebViewClient(new WebViewClient());
    web.setWebChromeClient(new WebChromeClient());
    setContentView(web);
    web.loadUrl("file:///android_asset/index.html");
  }

  private void dispatchNexiCallback(String id, JSONObject result) {
    String js = "window.__gustoNexiCallbacks && window.__gustoNexiCallbacks(" +
      JSONObject.quote(id) + "," + JSONObject.quote(result.toString()) + ");";
    mainHandler.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
  }

  private class NexiBridge {
    @JavascriptInterface public void startPayment(int cents, String callbackId) {
      paymentExecutor.execute(() -> {
        JSONObject result = new JSONObject();
        try {
          if (cents <= 0 || cents > 99999999) throw new Exception("Importo POS non valido");
          result = performPayment(cents);
        } catch (Exception e) {
          try {
            result.put("approved", false);
            result.put("error", e.getMessage() == null ? "Errore di comunicazione Nexi" : e.getMessage());
            result.put("uncertain", e instanceof SocketTimeoutException);
          } catch (Exception ignored) { }
        }
        dispatchNexiCallback(callbackId, result);
      });
    }
  }

  private JSONObject performPayment(int cents) throws Exception {
    String message = TERMINAL_ID + "0P" + CASH_REGISTER_ID + "0" + "00" + "0" + "0" +
      String.format(java.util.Locale.US, "%08d", cents) + String.format(java.util.Locale.US, "%128s", "") + "00000000";
    byte[] request = frame(message.getBytes(StandardCharsets.US_ASCII));
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(POS_IP, POS_PORT), 5000);
      socket.setSoTimeout(120000);
      InputStream in = socket.getInputStream();
      OutputStream out = socket.getOutputStream();
      out.write(request); out.flush();
      long deadline = System.currentTimeMillis() + 120000;
      while (System.currentTimeMillis() < deadline) {
        byte[] packet = readPacket(in);
        int first = packet[0] & 0xff;
        if (first == 0x06) continue;
        if (first == 0x15) throw new Exception("Nexi ha rifiutato il messaggio (NAK). Nessun nuovo tentativo automatico.");
        if (first == 0x01) continue;
        if (first != 0x02) continue;
        out.write(ackPacket()); out.flush();
        String response = new String(packet, 1, packet.length - 3, StandardCharsets.US_ASCII);
        if (response.length() < 12) throw new Exception("Risposta Nexi incompleta. Verifica il terminale prima di riprovare.");
        if (!TERMINAL_ID.equals(response.substring(0, 8))) throw new Exception("TML nella risposta Nexi diverso da quello configurato.");
        if (response.charAt(9) != 'E' && response.charAt(9) != 'V') throw new Exception("Tipo di risposta Nexi non riconosciuto.");
        String code = response.substring(10, 12);
        JSONObject data = new JSONObject();
        data.put("approved", "00".equals(code)); data.put("code", code);
        if ("00".equals(code)) {
          if (response.length() >= 40) data.put("authorizationCode", response.substring(34, 40).trim());
          if (response.length() >= 65) data.put("stan", response.substring(59, 65));
          data.put("message", "Pagamento approvato");
        } else {
          data.put("message", response.length() >= 36 ? response.substring(12, 36).trim() : "Pagamento non approvato");
        }
        return data;
      }
      throw new SocketTimeoutException("Nessun esito dal POS. Controlla il terminale e le transazioni prima di riprovare.");
    }
  }

  private static byte[] frame(byte[] message) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x02); out.write(message); out.write(0x03);
    byte[] body = out.toByteArray(); int lrc = 0x7f;
    for (byte b : body) lrc ^= (b & 0xff);
    out.write(lrc); return out.toByteArray();
  }
  private static byte[] ackPacket() { return new byte[] { 0x06, 0x03, (byte)(0x7f ^ 0x06 ^ 0x03) }; }

  private static byte[] readPacket(InputStream in) throws Exception {
    int first;
    do { first = in.read(); if (first < 0) throw new EOFException("Connessione Nexi interrotta: esito da verificare sul POS."); }
    while (first != 0x02 && first != 0x01 && first != 0x06 && first != 0x15);
    ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(first);
    if (first == 0x06 || first == 0x15) {
      int etx = in.read(), lrc = in.read();
      if (etx != 0x03 || lrc < 0 || (0x7f ^ first ^ etx) != lrc) throw new Exception("Conferma fisica Nexi non valida.");
      out.write(etx); out.write(lrc); return out.toByteArray();
    }
    int terminator = first == 0x02 ? 0x03 : 0x04, value;
    while ((value = in.read()) >= 0) { out.write(value); if (value == terminator) break; }
    if (value < 0) throw new EOFException("Pacchetto Nexi incompleto.");
    if (first == 0x01) return out.toByteArray();
    int lrc = in.read(); if (lrc < 0) throw new EOFException("LRC Nexi mancante."); out.write(lrc);
    byte[] packet = out.toByteArray(); int calculated = 0x7f;
    for (int i = 0; i < packet.length - 1; i++) calculated ^= packet[i] & 0xff;
    if (calculated != (packet[packet.length - 1] & 0xff)) throw new Exception("Controllo LRC Nexi non valido.");
    return packet;
  }

  private class CleanterBridge {
    @JavascriptInterface public void requestAsync(String method, String body, String callbackName) {
      printExecutor.execute(() -> {
        String result = request(method, body);
        String js = "window.__gustoPrintCallbacks && window.__gustoPrintCallbacks(" + JSONObject.quote(callbackName) + "," + JSONObject.quote(result) + ");";
        mainHandler.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
      });
    }
    @JavascriptInterface public String request(String method, String body) {
      HttpURLConnection c = null;
      try {
        c = (HttpURLConnection)new URL("http://127.0.0.1:9100" + ("GET".equals(method) ? "/health" : "/print")).openConnection();
        c.setRequestMethod("GET".equals(method) ? "GET" : "POST"); c.setConnectTimeout(5000); c.setReadTimeout(10000);
        if (!"GET".equals(method)) {
          c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
          try (OutputStream os = c.getOutputStream()) { os.write((body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8)); }
        }
        int status = c.getResponseCode(); InputStream in = status >= 200 && status < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) { String line; while ((line = r.readLine()) != null) sb.append(line); }
        JSONObject result = new JSONObject(); result.put("httpStatus", status); result.put("body", sb.toString()); return result.toString();
      } catch (Exception e) {
        try { JSONObject result = new JSONObject(); result.put("error", e.toString()); return result.toString(); }
        catch (Exception ignored) { return "{\\\"error\\\":\\\"request failed\\\"}"; }
      } finally { if (c != null) c.disconnect(); }
    }
  }
  @Override public void onBackPressed() { super.onBackPressed(); }
}
