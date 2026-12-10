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
import java.net.ServerSocket;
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
  private final ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private static final int ECR_PORT = 8081;
  private static final String TERMINAL_ID = "86270853";
  private static final String CASH_REGISTER_ID = "00000001";
  private volatile Socket posSocket;
  private volatile ServerSocket ecrServer;
  private volatile boolean serverRunning = false;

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
    startEcrServer();
  }

  private void startEcrServer() {
    if (serverRunning) return;
    serverRunning = true;
    serverExecutor.execute(() -> {
      try (ServerSocket server = new ServerSocket()) {
        ecrServer = server;
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(ECR_PORT));
        while (serverRunning && !isFinishing()) {
          Socket incoming = server.accept();
          incoming.setSoTimeout(120000);
          Socket previous = posSocket;
          if (previous != null) try { previous.close(); } catch (Exception ignored) {}
          posSocket = incoming;
          notifyJs("onConnection", "{\"connected\":true,\"port\":" + ECR_PORT + "}");
        }
      } catch (Exception e) {
        notifyJs("onConnection", "{\"connected\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
      } finally {
        serverRunning = false;
        ecrServer = null;
      }
    });
  }

  private void notifyJs(String method, String json) {
    String js = "window.GustoNexi && window.GustoNexi." + method + " && window.GustoNexi." + method + "(" + JSONObject.quote(json) + ");";
    mainHandler.post(() -> { if (web != null) web.evaluateJavascript(js, null); });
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
          Socket socket = awaitPosConnection(15000);
          synchronized (socket) {
            JSONObject status = requestStatus(socket);
            if (!"2".equals(status.optString("terminalStatus"))) {
              throw new Exception("POS non operativo o non allineato. Stato: " + status.optString("terminalStatus", "sconosciuto"));
            }
            result = performPayment(socket, cents);
          }
        } catch (Exception e) {
          try {
            result.put("approved", false);
            result.put("error", e.getMessage() == null ? "Errore di comunicazione Nexi" : e.getMessage());
            result.put("uncertain", e instanceof SocketTimeoutException);
          } catch (Exception ignored) {}
        }
        dispatchNexiCallback(callbackId, result);
      });
    }
    @JavascriptInterface public void checkStatus(String callbackId) {
      paymentExecutor.execute(() -> {
        JSONObject result = new JSONObject();
        try {
          Socket socket = awaitPosConnection(15000);
          synchronized (socket) { result = requestStatus(socket); }
        } catch (Exception e) {
          try { result.put("ok", false); result.put("error", String.valueOf(e.getMessage())); }
          catch (Exception ignored) {}
        }
        dispatchNexiCallback(callbackId, result);
      });
    }
  }

  private Socket awaitPosConnection(long timeoutMs) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      Socket socket = posSocket;
      if (socket != null && socket.isConnected() && !socket.isClosed()) return socket;
      Thread.sleep(200);
    }
    throw new SocketTimeoutException("POS non collegato al Comandiere. Verifica PosConnector e IP/porta ECR.");
  }

  private JSONObject requestStatus(Socket socket) throws Exception {
    String request = TERMINAL_ID + "0s";
    writeFrame(socket.getOutputStream(), request);
    String response = readApplicationMessage(socket);
    if (response.length() < 31 || !response.startsWith(TERMINAL_ID + "0s")) {
      throw new Exception("Risposta stato POS non valida.");
    }
    JSONObject result = new JSONObject();
    result.put("ok", true);
    result.put("terminalStatus", response.substring(30, 31));
    result.put("terminalDateTime", response.substring(20, 30));
    result.put("software", response.length() > 31 ? response.substring(31).trim() : "");
    return result;
  }

  private JSONObject performPayment(Socket socket, int cents) throws Exception {
    String amount = String.format(java.util.Locale.US, "%08d", cents);
    String request = TERMINAL_ID + "0P" + CASH_REGISTER_ID + "0" + "00" + "0" + "0" +
      amount + String.format(java.util.Locale.US, "%128s", "") + "00000000";
    writeFrame(socket.getOutputStream(), request);
    String response = readApplicationMessage(socket);
    if (response.length() < 71 || !response.startsWith(TERMINAL_ID + "0")) {
      throw new Exception("Risposta pagamento Nexi incompleta o non valida. Controlla il POS prima di riprovare.");
    }
    char responseCode = response.charAt(9);
    if (responseCode != 'E' && responseCode != 'V') throw new Exception("Tipo di risposta pagamento non riconosciuto.");
    String code = response.substring(10, 12);
    JSONObject data = new JSONObject();
    data.put("approved", "00".equals(code));
    data.put("code", code);
    if ("00".equals(code)) {
      data.put("authorizationCode", response.substring(34, 40).trim());
      data.put("stan", response.substring(59, 65).trim());
      data.put("message", "Pagamento approvato");
    } else {
      data.put("message", response.substring(12, 36).trim());
    }
    return data;
  }

  private static void writeFrame(OutputStream out, String payload) throws Exception {
    ByteArrayOutputStream frame = new ByteArrayOutputStream();
    frame.write(0x02);
    frame.write(payload.getBytes(StandardCharsets.US_ASCII));
    frame.write(0x03);
    byte[] body = frame.toByteArray();
    int lrc = 0x7f;
    for (byte b : body) lrc ^= (b & 0xff);
    out.write(body);
    out.write(lrc);
    out.flush();
  }

  private static String readApplicationMessage(Socket socket) throws Exception {
    InputStream in = socket.getInputStream();
    while (true) {
      int first = in.read();
      if (first < 0) throw new EOFException("POS ha chiuso la connessione. Esito da verificare sul terminale.");
      if (first == 0x06 || first == 0x15) {
        readAckTail(in, first);
        continue;
      }
      if (first == 0x01) {
        byte[] progress = new byte[21];
        int n = 0;
        while (n < progress.length) { int r = in.read(progress, n, progress.length - n); if (r < 0) throw new EOFException(); n += r; }
        continue;
      }
      if (first != 0x02) continue;
      ByteArrayOutputStream packet = new ByteArrayOutputStream();
      packet.write(first);
      int value;
      while ((value = in.read()) >= 0) { packet.write(value); if (value == 0x03) break; }
      if (value < 0) throw new EOFException("Pacchetto Nexi incompleto.");
      int lrc = in.read();
      if (lrc < 0) throw new EOFException("LRC Nexi mancante.");
      packet.write(lrc);
      byte[] bytes = packet.toByteArray();
      int calculated = 0x7f;
      for (int i = 0; i < bytes.length - 1; i++) calculated ^= bytes[i] & 0xff;
      if (calculated != (bytes[bytes.length - 1] & 0xff)) {
        writeAck(in, socket.getOutputStream(), false);
        throw new Exception("Controllo LRC Nexi non valido.");
      }
      writeAck(in, socket.getOutputStream(), true);
      return new String(bytes, 1, bytes.length - 3, StandardCharsets.US_ASCII);
    }
  }

  private static void readAckTail(InputStream in, int first) throws Exception {
    int etx = in.read(), lrc = in.read();
    if (etx != 0x03 || lrc < 0 || (0x7f ^ first ^ etx) != lrc) throw new Exception("ACK/NAK Nexi non valido.");
    if (first == 0x15) throw new Exception("POS ha rifiutato il messaggio (NAK).");
  }

  private static void writeAck(InputStream ignored, OutputStream out, boolean accepted) throws Exception {
    int code = accepted ? 0x06 : 0x15;
    out.write(new byte[] {(byte)code, 0x03, (byte)(0x7f ^ code ^ 0x03)});
    out.flush();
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
        c.setRequestMethod("GET".equals(method) ? "GET" : "POST");
        c.setConnectTimeout(5000); c.setReadTimeout(10000);
        if (!"GET".equals(method)) {
          c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
          try (OutputStream os = c.getOutputStream()) { os.write((body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8)); }
        }
        int status = c.getResponseCode();
        InputStream in = status >= 200 && status < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) { String line; while ((line = r.readLine()) != null) sb.append(line); }
        JSONObject result = new JSONObject(); result.put("httpStatus", status); result.put("body", sb.toString()); return result.toString();
      } catch (Exception e) {
        try { JSONObject result = new JSONObject(); result.put("error", e.toString()); return result.toString(); }
        catch (Exception ignored) { return "{\"error\":\"request failed\"}"; }
      } finally { if (c != null) c.disconnect(); }
    }
  }

  @Override protected void onDestroy() {
    serverRunning = false;
    try { if (posSocket != null) posSocket.close(); } catch (Exception ignored) {}
    try { if (ecrServer != null) ecrServer.close(); } catch (Exception ignored) {}
    printExecutor.shutdownNow();
    paymentExecutor.shutdownNow();
    serverExecutor.shutdownNow();
    super.onDestroy();
  }
}
