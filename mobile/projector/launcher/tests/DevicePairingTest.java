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
  check(remote.contains("remote")&&!remote.contains("power")&&!remote.contains("capture"),
   "remote recortado: "+remote);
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
  System.out.println("DevicePairingTest ok");
 }
}
