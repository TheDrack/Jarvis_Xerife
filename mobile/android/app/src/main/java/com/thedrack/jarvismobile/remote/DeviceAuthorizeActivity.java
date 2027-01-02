package com.thedrack.jarvismobile.remote;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import com.thedrack.jarvismobile.DotProjectorStore;
import org.json.JSONObject;
/**
 * Autorizacao de funcao nova neste celular (pareamento por
 * dispositivo, 29/12/2026). O Jarvis Mobile pedia ao Remote
 * separado; com o Remote descontinuado (02/01/2027) o pedido e a
 * confirmacao moram no proprio Jarvis Mobile: quem ja esta pareado
 * com o projetor neste celular autoriza a funcao nova com um toque,
 * sem codigo digitado, sem IP e sem token na tela. A credencial ja
 * pareada nunca sai daqui; so o token novo da funcao volta no
 * resultado da activity.
 */
public class DeviceAuthorizeActivity extends Activity{
 @Override protected void onCreate(Bundle saved){
  super.onCreate(saved);
  // Fechada para outros apps (exported=false); so o proprio Jarvis
  // Mobile chega aqui. Outro app nao vira funcao deste dispositivo
  // nem com toque distraido.
  String caller=getCallingPackage();
  if(caller!=null&&!getPackageName().equals(caller)){
   setResult(RESULT_CANCELED);finish();return;}
  final String function=RemoteDevicePairing.sanitizeFunction(
   getIntent()==null?null:getIntent().getStringExtra("function"));
  if(function==null){setResult(RESULT_CANCELED);finish();return;}
  final String[] cred=deviceCredential();
  if(cred==null){
   new AlertDialog.Builder(DeviceAuthorizeActivity.this)
    .setTitle("Pareamento por dispositivo")
    .setMessage("O Jarvis Mobile ainda nao esta pareado com o projetor "
      +"neste celular. Pareie o controle primeiro (QR Code ou codigo "
      +"de 6 digitos da tela do projetor); depois a funcao nova entra "
      +"sem codigo.")
    .setPositiveButton("Entendi",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){setResult(RESULT_CANCELED);finish();}})
    .setOnCancelListener(new DialogInterface.OnCancelListener(){public void onCancel(DialogInterface d){setResult(RESULT_CANCELED);finish();}})
    .show();
   return;}
  final String ip=cred[0],token=cred[1],pairedDeviceId=cred[2];
  final int port;
  try{port=Integer.parseInt(cred[3]);}
  catch(Exception e){setResult(RESULT_CANCELED);finish();return;}
  new AlertDialog.Builder(DeviceAuthorizeActivity.this)
   .setTitle("Autorizar neste celular?")
   .setMessage("O "+RemoteDevicePairing.functionLabel(function)
     +" vai usar o pareamento deste celular com o projetor, com "
     +"permissao propria e revogacao junto do dispositivo. "
     +"Nenhum codigo precisa ser digitado.")
   .setPositiveButton("Autorizar",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){authorize(function,ip,token,pairedDeviceId,port);}})
   .setNegativeButton("Agora nao",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){setResult(RESULT_CANCELED);finish();}})
   .setOnCancelListener(new DialogInterface.OnCancelListener(){public void onCancel(DialogInterface d){setResult(RESULT_CANCELED);finish();}})
   .show();}

 /** ip, token, paired_device_id, porta do pareamento existente neste celular. */
 private String[] deviceCredential(){
  // Credencial do proprio app (funcao remote do controle) primeiro;
  // depois a credencial de dono guardada pela pagina do controle.
  try{
   DotProjectorStore.Pairing p=new DotProjectorStore(this,"remote").pairing();
   if(p!=null&&p.getIp()!=null&&!p.getIp().trim().isEmpty()
     &&p.getToken()!=null&&!p.getToken().trim().isEmpty()){
    return new String[]{p.getIp().trim(),p.getToken().trim(),
      p.getPairedDeviceId()==null?"":p.getPairedDeviceId().trim(),
      String.valueOf(p.getPort())};}
  }catch(Throwable ignored){}
  String ip=getSharedPreferences("wifi",MODE_PRIVATE).getString("ip","");
  String token=getSharedPreferences("wifi",MODE_PRIVATE).getString("token","");
  if(ip!=null&&!ip.trim().isEmpty()&&token!=null&&!token.trim().isEmpty()){
   return new String[]{ip.trim(),token.trim(),"",String.valueOf(WifiChannel.PORT)};}
  return null;}

 private void authorize(final String function,final String ip,
   final String token,final String pairedDeviceId,final int port){
  new Thread(new Runnable(){public void run(){
   String error=null;Intent result=new Intent();
   try{
    JSONObject payload=new JSONObject();
    payload.put("function",function);
    payload.put("device_name","Celular");
    payload.put("name","remote".equals(function)
      ?"Jarvis mobile remote":"Jarvis "+function);
    if(pairedDeviceId!=null&&!pairedDeviceId.isEmpty()){
     payload.put("paired_device_id",pairedDeviceId);}
    WifiChannel.Result r=WifiChannel.request(ip,port,token,"POST",
     "/pair/device/enroll",payload,4000,8000);
    JSONObject root=r.json();
    if(r.ok()&&root.optBoolean("ok",false)
      &&!root.optString("token","").isEmpty()){
     result.putExtra("token",root.optString("token"));
     result.putExtra("client_id",root.optString("client_id"));
     result.putExtra("paired_device_id",root.optString("paired_device_id"));
     result.putExtra("projector_device_id",root.optString("device_id"));
     result.putExtra("function",function);
     result.putExtra("ip",ip);
     result.putExtra("port",port);
    }else{
     error=RemoteDevicePairing.enrollFailureMessage(
      r.code,root.optString("error",""),r.error);
    }
   }catch(Exception e){
    error=RemoteDevicePairing.enrollFailureMessage(
     0,"",e.getClass().getSimpleName()
      +(e.getMessage()==null?"":": "+e.getMessage()));
   }
   final String err=error;
   runOnUiThread(new Runnable(){public void run(){
    if(err==null){setResult(RESULT_OK,result);finish();}
    else new AlertDialog.Builder(DeviceAuthorizeActivity.this)
     .setTitle("Pareamento por dispositivo")
     .setMessage(err)
     .setPositiveButton("Entendi",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){setResult(RESULT_CANCELED);finish();}})
     .setOnCancelListener(new DialogInterface.OnCancelListener(){public void onCancel(DialogInterface d){setResult(RESULT_CANCELED);finish();}})
     .show();}});
  }}).start();}
}
