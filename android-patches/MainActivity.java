package it.gusto.comandiere;
import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.*;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.*;

public class MainActivity extends Activity {
  private WebView web;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService printer = Executors.newSingleThreadExecutor();
  private final ExecutorService payments = Executors.newSingleThreadExecutor();
  private static final String POS_IP="10.47.132.186";
  private static final int POS_PORT=8081;
  @Override public void onCreate(Bundle b) {
    super.onCreate(b);
    web=new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setAllowFileAccess(true);
    web.addJavascriptInterface(new CleanterBridge(),"GustoCleanter");
    web.addJavascriptInterface(new NexiBridge(),"GustoNexi");
    web.setWebViewClient(new WebViewClient());
    web.setWebChromeClient(new WebChromeClient());
    setContentView(web); web.loadUrl("file:///android_asset/index.html");
  }
  private void callback(String id, JSONObject data) {
    String js="window.__gustoNexiCallbacks && window.__gustoNexiCallbacks("+JSONObject.quote(id)+","+JSONObject.quote(data.toString())+");";
    main.post(()->{if(web!=null)web.evaluateJavascript(js,null);});
  }
  private class NexiBridge {
    @JavascriptInterface public void startPayment(int cents,String id) {
      payments.execute(()->{
        JSONObject result=new JSONObject();
        try {
          if(cents<=0||cents>99999999)throw new Exception("Importo POS non valido");
          String m="00000000"+"0"+"P"+"00000001"+"0"+"00"+"0"+"0"+String.format(Locale.US,"%08d",cents)+String.format(Locale.US,"%-128s","")+"00000000";
          try(Socket s=new Socket()){
            s.connect(new InetSocketAddress(POS_IP,POS_PORT),5000); s.setSoTimeout(125000);
            InputStream in=s.getInputStream(); OutputStream out=s.getOutputStream();
            out.write(frame(m.getBytes(StandardCharsets.US_ASCII))); out.flush();
            long until=System.currentTimeMillis()+120000; boolean done=false;
            while(!done&&System.currentTimeMillis()<until){
              byte[] p=readPacket(in); int type=p[0]&255;
              if(type==0x06)continue;
              if(type==0x15)throw new Exception("Nexi ha rifiutato la richiesta (NAK)");
              if(type==0x01)continue;
              if(type!=0x02)continue;
              out.write(ack());out.flush();
              String r=new String(p,1,p.length-3,StandardCharsets.US_ASCII);
              if(r.length()<12||r.charAt(9)!='E')throw new Exception("Risposta Nexi non riconosciuta");
              String code=r.substring(10,12);
              result.put("approved","00".equals(code)); result.put("code",code);
              result.put("message","00".equals(code)?"Pagamento approvato":(r.length()>=36?r.substring(12,36).trim():"Pagamento negato"));
              if(r.length()>=66){result.put("authorizationCode",r.substring(34,40).trim());result.put("stan",r.substring(59,65));}
              done=true;
            }
            if(!done)throw new SocketTimeoutException("Nessun esito dal POS: controlla il terminale prima di riprovare.");
          }
        }catch(Exception e){try{result.put("approved",false);result.put("error",e.getMessage()==null?e.toString():e.getMessage());}catch(Exception ignored){}}
        callback(id,result);
      });
    }
  }
  private static byte[] frame(byte[] m)throws Exception{
    ByteArrayOutputStream b=new ByteArrayOutputStream();b.write(2);b.write(m);b.write(3);
    byte[] a=b.toByteArray();int x=0x7f;for(byte v:a)x^=v&255;b.write(x);return b.toByteArray();
  }
  // Protocollo Nexi: ACK, ETX, LRC (senza STX).
  private static byte[] ack(){return new byte[]{6,3,(byte)(0x7f^6^3)};}
  private static byte[] readPacket(InputStream in)throws Exception{
    int first;do{first=in.read();if(first<0)throw new EOFException("Connessione POS interrotta");}while(first!=2&&first!=1&&first!=6&&first!=21);
    ByteArrayOutputStream b=new ByteArrayOutputStream();b.write(first);
    if(first==6||first==21){int e=in.read(),l=in.read();if(e!=3||l<0||(0x7f^first^e)!=l)throw new Exception("Conferma Nexi non valida");b.write(e);b.write(l);return b.toByteArray();}
    int end=first==2?3:4,v;while((v=in.read())>=0){b.write(v);if(v==end)break;}if(v<0)throw new EOFException("Pacchetto Nexi incompleto");
    if(first==1)return b.toByteArray();
    int l=in.read();if(l<0)throw new EOFException("LRC Nexi mancante");b.write(l);
    byte[] p=b.toByteArray();int x=0x7f;for(int i=0;i<p.length-1;i++)x^=p[i]&255;if(x!=(p[p.length-1]&255))throw new Exception("LRC Nexi non valido");return p;
  }
  private class CleanterBridge {
    @JavascriptInterface public void requestAsync(String method,String body,String id){
      printer.execute(()->{String r=request(method,body);String js="window.__gustoPrintCallbacks && window.__gustoPrintCallbacks("+JSONObject.quote(id)+","+JSONObject.quote(r)+");";main.post(()->{if(web!=null)web.evaluateJavascript(js,null);});});
    }
    @JavascriptInterface public String request(String method,String body){
      HttpURLConnection c=null;try{
        c=(HttpURLConnection)new URL("http://127.0.0.1:9100"+("GET".equals(method)?"/health":"/print")).openConnection();
        c.setRequestMethod("GET".equals(method)?"GET":"POST");c.setConnectTimeout(5000);c.setReadTimeout(10000);
        if(!"GET".equals(method)){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json; charset=utf-8");try(OutputStream o=c.getOutputStream()){o.write((body==null?"{}":body).getBytes(StandardCharsets.UTF_8));}}
        int status=c.getResponseCode();InputStream in=status>=200&&status<400?c.getInputStream():c.getErrorStream();StringBuilder out=new StringBuilder();
        if(in!=null)try(BufferedReader r=new BufferedReader(new InputStreamReader(in,StandardCharsets.UTF_8))){String line;while((line=r.readLine())!=null)out.append(line);}
        JSONObject j=new JSONObject();j.put("httpStatus",status);j.put("body",out.toString());return j.toString();
      }catch(Exception e){return "{\"error\":"+JSONObject.quote(e.toString())+"}";}finally{if(c!=null)c.disconnect();}
    }
  }
  @Override public void onBackPressed(){super.onBackPressed();}
}