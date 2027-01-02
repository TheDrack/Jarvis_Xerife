package com.thedrack.jarvismobile.remote;
/**
 * Pareamento por dispositivo (29/12/2026): o controle do proprio
 * Jarvis Mobile ja pareado neste celular autoriza funcao nova
 * (DOT, Power/Sleep) com um toque, sem codigo de 6 digitos. O
 * Remote separado foi descontinuado (02/01/2027). Logica pura do
 * pedido/resposta; a credencial existente nunca sai daqui, so o
 * token novo da funcao volta no resultado da activity.
 */
final class RemoteDevicePairing{
 private RemoteDevicePairing(){}
 static String sanitizeFunction(String in){
  if(in==null)return null;
  String f=in.trim().toLowerCase(java.util.Locale.US);
  if(f.length()<2||f.length()>24)return null;
  for(int i=0;i<f.length();i++){char ch=f.charAt(i);
   if(!((ch>='a'&&ch<='z')||(ch>='0'&&ch<='9')||ch=='_'||ch=='-'))return null;}
  // Funcao sensivel solta nao; "remote" e o controle interno do
  // Jarvis Mobile (Power/Sleep com um toque, 30/12/2026), pedido
  // so pelo Mobile e confirmado neste dialogo.
  if("admin".equals(f)||"power".equals(f)||"capture".equals(f))return null;
  return f;}
 static String functionLabel(String function){
  if("dot".equals(function))return "DOT (voz do Jarvis Mobile)";
  if("remote".equals(function))return "controle interno do Jarvis Mobile, incluindo Power e Sleep do projetor";
  return function;}
 /**
  * Mensagem falavel quando o pareamento por dispositivo falha
  * (02/01/2027): separa falha de rede, credencial recusada e
  * projetor antigo, sempre com o codigo. O usuario sabe o que
  * conferir sem suporte manual.
  */
 static String enrollFailureMessage(int httpCode,String projectorError,String transportError){
  if(transportError!=null&&!transportError.trim().isEmpty()){
   String t=transportError.toLowerCase(java.util.Locale.US);
   if(t.contains("timeout")||t.contains("timed out"))
    return "O projetor nao respondeu a tempo. Confira se ele esta ligado, no mesmo Wi-Fi e com o IP certo.";
   if(t.contains("refused"))
    return "O projetor recusou a conexao. Confira o IP e se a pagina de controle ainda aponta para ele.";
   if(t.contains("unknownhost")||t.contains("unreachable")||t.contains("noroute"))
    return "Nao achei o projetor nesse endereco. Confira se o celular esta no mesmo Wi-Fi.";
   return "Nao consegui falar com o projetor para autorizar. Confira se ele esta ligado e no mesmo Wi-Fi.";}
  if(httpCode==401||httpCode==403)
   return "O projetor recusou a credencial deste celular (codigo "+httpCode+"). Ela pode ter sido revogada: pareie o controle de novo pelo QR Code ou pelo codigo da tela.";
  if(httpCode==404)
   return "O projetor nao tem a autorizacao por dispositivo (codigo 404). Atualize o Launcher do projetor ou use o codigo de 6 digitos.";
  String why=projectorError==null?"":projectorError.trim();
  return "O projetor nao autorizou a funcao nova (codigo "+httpCode
   +(why.isEmpty()?"":", "+why)+"). Confira se ele esta ligado e no mesmo Wi-Fi.";}
}
