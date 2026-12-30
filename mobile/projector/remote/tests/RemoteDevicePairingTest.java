package com.thedrackjesus.jarvisremotehid;
public class RemoteDevicePairingTest{
 static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
 public static void main(String[] a){
  check("dot".equals(RemoteDevicePairing.sanitizeFunction(" DOT ")),"dot ok");
  check("remote".equals(RemoteDevicePairing.sanitizeFunction("remote")),"remote interno autorizado com um toque");
  check(RemoteDevicePairing.functionLabel("remote").contains("Power"),"rotulo declara Power");
  check(RemoteDevicePairing.sanitizeFunction("power")==null,"power negado");
  check(RemoteDevicePairing.sanitizeFunction("capture")==null,"capture negado");
  check(RemoteDevicePairing.sanitizeFunction("admin")==null,"admin negado");
  check(RemoteDevicePairing.sanitizeFunction("dot;rm")==null,"invalido");
  check(RemoteDevicePairing.functionLabel("dot").contains("DOT"),"rotulo");
  System.out.println("RemoteDevicePairingTest ok");
 }
}
