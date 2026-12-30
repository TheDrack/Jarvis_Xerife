package com.thedrackjesus.jarvislauncher;
import java.util.*;
public class DevicePairingTest{
 static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
 public static void main(String[] a){
  check("dot".equals(DevicePairing.sanitizeFunction(" DOT ")),"dot ok");
  check(DevicePairing.sanitizeFunction("a")==null,"curto demais");
  check(DevicePairing.sanitizeFunction("dot;rm")==null,"caractere invalido");
  check(DevicePairing.sanitizeFunction(null)==null,"null");
  Set<String> dot=DevicePairing.scopesForFunction("dot",
   Arrays.asList("status","navigate","open","message","power","capture","admin","remote"));
  check(dot.equals(new HashSet<String>(Arrays.asList("status","navigate","open","message"))),
   "dot sem power/capture/admin/remote: "+dot);
  check(DevicePairing.scopesForFunction("dot",null).equals(dot),"dot padrao = teto");
  Set<String> remote=DevicePairing.scopesForFunction("remote",
   Arrays.asList("remote","power","capture"));
  check(remote.contains("remote")&&remote.contains("power")&&!remote.contains("capture"),
   "remote com power autorizado, sem capture: "+remote);
  check(DevicePairing.powerDigestExempt("remote","power_off"),"remote power sem digest");
  check(DevicePairing.powerDigestExempt("remote","screen_toggle"),"remote sleep sem digest");
  check(!DevicePairing.powerDigestExempt("remote","capture"),"capture segue digest");
  check(!DevicePairing.powerDigestExempt("dot","power_off"),"dot nunca isento");
  check(!DevicePairing.powerDigestExempt(null,"power_off"),"ia pareada segue digest");
  Set<String> future=DevicePairing.scopesForFunction("hud",
   Arrays.asList("navigate","open","power"));
  check(future.equals(new HashSet<String>(Arrays.asList("status","message"))),
   "funcao futura nasce minima: "+future);
  check(DevicePairing.canAuthorizeFunction(true,null),"dono autoriza");
  check(DevicePairing.canAuthorizeFunction(false,
   new HashSet<String>(Arrays.asList("remote","status"))),"remote autoriza");
  check(!DevicePairing.canAuthorizeFunction(false,
   new HashSet<String>(Arrays.asList("status","navigate","open","message"))),
   "dot nao autoriza");
  check(!DevicePairing.canAuthorizeFunction(false,null),"anonimo nao autoriza");
  check("Celular".equals(DevicePairing.sanitizeDeviceName("  ")),"nome padrao");
  check("123 456".equals(DevicePairing.groupedCode("123456")),"codigo agrupado");
  check("".equals(DevicePairing.groupedCode(null)),"codigo null");
  check("5:00".equals(DevicePairing.remainingLabel(300000L,0L)),"restante 5:00");
  check("0:07".equals(DevicePairing.remainingLabel(7000L,0L)),"restante 0:07");
  check("0:00".equals(DevicePairing.remainingLabel(0L,9999L)),"vencido 0:00");
  System.out.println("DevicePairingTest ok");
 }
}
