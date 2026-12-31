package com.thedrackjesus.jarvislauncher;
import java.util.*;
public class OwnerRouteGuardTest{
 static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
 public static void main(String[] a){
  // Guarda do bootstrap: sem rota de dono substituta, nao fecha.
  check(!OwnerRouteGuard.mayCloseAdb(false),
   "sem maintenance viva, ADB nao fecha");
  check(OwnerRouteGuard.mayCloseAdb(true),
   "com maintenance viva, ADB pode fechar");
  // Teto da funcao maintenance: so maintenance+status.
  Set<String> maint=DevicePairing.scopesForFunction("maintenance",
   Arrays.asList("maintenance","status","admin","capture","remote","power","navigate"));
  check(maint.equals(new HashSet<String>(Arrays.asList("maintenance","status"))),
   "maintenance sem admin/capture/remote/power: "+maint);
  // Usuario pelo app nunca concede maintenance; dono concede.
  check(!DevicePairing.canAuthorizeFunction(false,
   new HashSet<String>(Arrays.asList("remote","status")),"maintenance"),
   "remote nao concede maintenance");
  check(!DevicePairing.canAuthorizeFunction(false,
   new HashSet<String>(Arrays.asList("status","navigate")),"maintenance"),
   "dot nao concede maintenance");
  check(DevicePairing.canAuthorizeFunction(true,null,"maintenance"),
   "dono concede maintenance");
  check(DevicePairing.canAuthorizeFunction(false,
   new HashSet<String>(Arrays.asList("remote")),"dot"),
   "remote segue autorizando dot");
  // Modo cliente nunca recebe maintenance.
  check(ProductMode.clientScopeDenied("maintenance"),
   "cliente sem maintenance");
  check(ProductMode.deniedScopes().contains("maintenance"),
   "maintenance nos escopos negados do cliente");
  System.out.println("OwnerRouteGuardTest OK");
 }
}
