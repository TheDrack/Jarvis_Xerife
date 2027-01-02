package com.thedrackjesus.jarvislauncher;
import java.util.*;
/**
 * Pareamento por dispositivo (decisao do Comandante, 29/12/2026):
 * o celular pareia uma vez com o projetor e as funcoes dele
 * (Remote, DOT, futuras) vivem sob a mesma identidade de
 * dispositivo, cada uma com seu escopo e sua credencial, com
 * revogacao unica do dispositivo. Configurar dois apps nao pode
 * custar dois codigos: quem ja esta pareado neste aparelho
 * autoriza a funcao nova com um toque, sem codigo digitado.
 *
 * Logica pura (sem Android), testavel em JVM: teto de escopos por
 * funcao e quem pode autorizar funcao nova. Nenhuma funcao ganha
 * capture/admin por este caminho. Power: decisao do Comandante em
 * 30/12/2026 ("Autorizo Power/Sleep no Mobile com um toque") -- so
 * a funcao remote (controle do celular dele, autorizada com um
 * toque por quem ja esta pareado neste dispositivo ou pelo codigo
 * da tela Conectar celular) tem power; DOT continua sem power e
 * IA pareada continua no digest por chamada.
 */
final class DevicePairing{
 static final String FUNCTION_REMOTE="remote";
 static final String FUNCTION_DOT="dot";
 // Rota de dono pelo Termux (31/12/2026): manutencao separada
 // da rota de usuario pelo app. So nasce com presenca na tela
 // em modo dono ou autorizada pelo dono; app de usuario nunca
 // a concede e modo cliente nunca a recebe.
 static final String FUNCTION_MAINTENANCE="maintenance";
 private DevicePairing(){}
 /** Nome de funcao aceito, ou null. Minusculas, [a-z0-9_-], 2..24. */
 static String sanitizeFunction(String in){
  if(in==null)return null;
  String f=in.trim().toLowerCase(Locale.US);
  if(f.length()<2||f.length()>24)return null;
  for(int i=0;i<f.length();i++){char ch=f.charAt(i);
   if(!((ch>='a'&&ch<='z')||(ch>='0'&&ch<='9')||ch=='_'||ch=='-'))return null;}
  return f;}
 /**
  * Teto de escopos da funcao. DOT e voz/midia: status, navigate,
  * open, message -- sem power, sem capture. Remote e o controle
  * do celular: remote + familia de navegacao + power (Power/Sleep
  * autorizados com um toque, 30/12/2026; sem capture/admin).
  * Funcao futura desconhecida nasce no minimo (status/message),
  * nunca ampla.
  */
 static Set<String> scopeCap(String function){
  if(FUNCTION_REMOTE.equals(function))
   return new HashSet<String>(Arrays.asList("remote","status","navigate","open","message","power"));
  if(FUNCTION_DOT.equals(function))
   return new HashSet<String>(Arrays.asList("status","navigate","open","message"));
  if(FUNCTION_MAINTENANCE.equals(function))
   return new HashSet<String>(Arrays.asList("maintenance","status"));
  return new HashSet<String>(Arrays.asList("status","message"));}
 /** Escopos pedidos recortados pelo teto da funcao; vazio = teto. */
 static Set<String> scopesForFunction(String function,Collection<String> wanted){
  Set<String> cap=scopeCap(function);
  if(wanted==null||wanted.isEmpty())return cap;
  Set<String> out=new HashSet<String>();
  for(String s:wanted)if(cap.contains(s))out.add(s);
  return out.isEmpty()?cap:out;}
 /**
  * Quem autoriza funcao nova neste dispositivo: o dono (token
  * permanente, ex. Remote ja pareado) ou cliente do proprio
  * dispositivo com escopo remote. DOT nao autoriza ninguem:
  * funcao de voz nao vira porta de entrada de outra funcao.
  */
 static boolean canAuthorizeFunction(boolean owner,Set<String> authorizerScopes){
  return canAuthorizeFunction(owner,authorizerScopes,null);}
 static boolean canAuthorizeFunction(boolean owner,Set<String> authorizerScopes,String function){
  if(owner)return true;
  // Manutencao e rota de dono: cliente de usuario (remote/dot)
  // nunca a concede, nem para o proprio dispositivo.
  if(FUNCTION_MAINTENANCE.equals(function))return false;
  return authorizerScopes!=null&&authorizerScopes.contains("remote");}
 /**
  * Digest por chamada e para IA pareada. A funcao remote do
  * celular do dono, autorizada com um toque, ja e a aprovacao
  * humana para Power/Sleep (confirmacao explicita na UI/voz);
  * exigir digest dela travaria o botao sem ganho. So estas acoes
  * de power, so nesta funcao; capture e qualquer outra funcao
  * continuam no digest.
  */
 static boolean powerDigestExempt(String function,String action){
  if(!FUNCTION_REMOTE.equals(function))return false;
  return "power_off".equals(action)||"standby".equals(action)
   ||"wake".equals(action)||"screen_toggle".equals(action)
   ||"screen_blank".equals(action)||"screen_wake".equals(action);}
 /** Codigo de 6 digitos agrupado p/ leitura na TV: "123 456". */
 static String groupedCode(String code){
  if(code==null)return "";
  String c=code.trim();
  if(c.length()!=6)return c;
  return c.substring(0,3)+" "+c.substring(3);}
 /** Tempo restante do codigo em m:ss; vencido = "0:00". */
 static String remainingLabel(long expiresAtMs,long nowMs){
  long left=Math.max(0L,expiresAtMs-nowMs);
  long sec=(left+999L)/1000L;
  return (sec/60L)+":"+String.format("%02d",sec%60L);}
 /** Nome exibivel do dispositivo, limitado e sem vazio. */
 static String sanitizeDeviceName(String in){
  if(in==null||in.trim().isEmpty())return "Celular";
  String n=in.trim();
  return n.substring(0,Math.min(60,n.length()));}
}
