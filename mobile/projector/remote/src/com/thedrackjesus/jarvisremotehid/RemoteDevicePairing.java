package com.thedrackjesus.jarvisremotehid;
/**
 * Pareamento por dispositivo (29/12/2026): o Remote ja pareado
 * neste celular autoriza funcao nova (DOT) com um toque, sem
 * codigo de 6 digitos. Logica pura do pedido/resposta; a
 * credencial do Remote nunca sai daqui, so o token novo da
 * funcao volta para o app que pediu, via resultado da activity.
 */
final class RemoteDevicePairing{
 static final String ACTION_AUTHORIZE=
  "com.thedrackjesus.jarvisremotehid.AUTHORIZE_DEVICE_FUNCTION";
 private RemoteDevicePairing(){}
 static String sanitizeFunction(String in){
  if(in==null)return null;
  String f=in.trim().toLowerCase(java.util.Locale.US);
  if(f.length()<2||f.length()>24)return null;
  for(int i=0;i<f.length();i++){char ch=f.charAt(i);
   if(!((ch>='a'&&ch<='z')||(ch>='0'&&ch<='9')||ch=='_'||ch=='-'))return null;}
  // Remote nao autoriza a si mesmo nem funcao sensivel.
  if("remote".equals(f)||"admin".equals(f)||"power".equals(f)
    ||"capture".equals(f))return null;
  return f;}
 static String functionLabel(String function){
  if("dot".equals(function))return "DOT (voz do Jarvis Mobile)";
  return function;}
}
