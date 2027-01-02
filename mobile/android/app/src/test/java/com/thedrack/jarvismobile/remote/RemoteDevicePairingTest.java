package com.thedrack.jarvismobile.remote;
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
  check(RemoteDevicePairing.enrollFailureMessage(0,"","SocketTimeoutException: timeout").contains("tempo"),"timeout declarado");
  check(RemoteDevicePairing.enrollFailureMessage(0,"","ConnectException: Connection refused").contains("recusou a conexao"),"conexao recusada");
  check(RemoteDevicePairing.enrollFailureMessage(403,"","").contains("revogada"),"403 declara revogacao");
  check(RemoteDevicePairing.enrollFailureMessage(403,"","").contains("403"),"codigo no 403");
  check(RemoteDevicePairing.enrollFailureMessage(404,"","").contains("Launcher"),"404 pede atualizar Launcher");
  check(RemoteDevicePairing.enrollFailureMessage(500,"authorizer_cannot_enroll","").contains("authorizer_cannot_enroll"),"erro do projetor incluido");
  System.out.println("RemoteDevicePairingTest ok");
 }
}
