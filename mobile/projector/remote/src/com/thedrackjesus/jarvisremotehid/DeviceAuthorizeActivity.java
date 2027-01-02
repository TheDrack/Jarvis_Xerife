package com.thedrackjesus.jarvisremotehid;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import org.json.JSONObject;
/**
 * Autorizacao de funcao nova neste dispositivo (pareamento por
 * dispositivo, 29/12/2026). O Jarvis Mobile pede, o Comandante
 * confirma com um toque aqui no Remote -- que ja esta pareado
 * com o projetor -- e o projetor emite a credencial da funcao
 * sob a identidade deste celular. Sem codigo digitado, sem IP,
 * sem token na tela. A credencial do Remote nao sai do app;
 * volta so o token novo da funcao, no resultado da activity.
 */
public class DeviceAuthorizeActivity extends Activity{
 @Override protected void onCreate(Bundle saved){
  super.onCreate(saved);
  // So o Jarvis Mobile pede; outro app nao vira funcao deste
  // dispositivo nem com toque distraido.
  if(!"com.thedrack.jarvismobile".equals(getCallingPackage())){
   setResult(RESULT_CANCELED);finish();return;}
  final String function=RemoteDevicePairing.sanitizeFunction(
   getIntent()==null?null:getIntent().getStringExtra("function"));
  if(function==null){setResult(RESULT_CANCELED);finish();return;}
  String ip=getSharedPreferences("wifi",MODE_PRIVATE).getString("ip","");
  String token=getSharedPreferences("wifi",MODE_PRIVATE).getString("token","");
  if(ip==null||ip.trim().isEmpty()||token==null||token.trim().isEmpty()){
   new AlertDialog.Builder(DeviceAuthorizeActivity.this)
    .setTitle("Pareamento por dispositivo")
    .setMessage("O Jarvis Remote ainda nao esta pareado com o projetor "
      +"neste celular. Pareie o Remote primeiro (QR na tela do "
      +"projetor); depois a funcao nova entra sem codigo.")
    .setPositiveButton("Entendi",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){setResult(RESULT_CANCELED);finish();}})
    .setOnCancelListener(new DialogInterface.OnCancelListener(){public void onCancel(DialogInterface d){setResult(RESULT_CANCELED);finish();}})
    .show();
   return;}
  new AlertDialog.Builder(DeviceAuthorizeActivity.this)
   .setTitle("Autorizar neste celular?")
   .setMessage("O "+RemoteDevicePairing.functionLabel(function)
     +" vai usar o pareamento deste celular com o projetor, com "
     +"permissao propria e revogacao junto do dispositivo. "
     +"Nenhum codigo precisa ser digitado.")
   .setPositiveButton("Autorizar",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){authorize(function,ip.trim(),token.trim());}})
   .setNegativeButton("Agora nao",new DialogInterface.OnClickListener(){public void onClick(DialogInterface d,int w){setResult(RESULT_CANCELED);finish();}})
   .setOnCancelListener(new DialogInterface.OnCancelListener(){public void onCancel(DialogInterface d){setResult(RESULT_CANCELED);finish();}})
   .show();}
 private void authorize(final String function,final String ip,final String token){
  new Thread(new Runnable(){public void run(){
   String error=null;Intent result=new Intent();
   try{
    JSONObject payload=new JSONObject();
    payload.put("function",function);
    payload.put("device_name","Celular");
    payload.put("name","Jarvis "+function);
    WifiChannel.Result r=WifiChannel.request(ip,token,"POST",
     "/pair/device/enroll",payload,8000);
    JSONObject root=r.json();
    if(r.ok()&&root.optBoolean("ok",false)
      &&!root.optString("token","").isEmpty()){
     result.putExtra("token",root.optString("token"));
     result.putExtra("client_id",root.optString("client_id"));
     result.putExtra("paired_device_id",root.optString("paired_device_id"));
     result.putExtra("projector_device_id",root.optString("device_id"));
     result.putExtra("function",function);
     result.putExtra("ip",ip);
     result.putExtra("port",WifiChannel.PORT);
    }else{
     error="O projetor nao autorizou a funcao nova. "
      +"Confira se ele esta ligado e no mesmo Wi-Fi.";
    }
   }catch(Exception e){
    error="Nao consegui falar com o projetor para autorizar.";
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
