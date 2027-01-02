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
}
