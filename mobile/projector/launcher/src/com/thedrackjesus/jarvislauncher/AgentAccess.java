package com.thedrackjesus.jarvislauncher;
import android.content.Context;import android.content.SharedPreferences;
import org.json.JSONArray;import org.json.JSONObject;
import java.nio.charset.StandardCharsets;import java.security.MessageDigest;import java.security.SecureRandom;import java.util.*;
/** Per-device identity and scoped, revocable AI client tokens. Raw client tokens are never stored. */
final class AgentAccess{
 private static final String P="jarvis_agent_access";
 static final Set<String> DEFAULT_SCOPES=new HashSet<String>(Arrays.asList("status","navigate","open","message"));
 // v4.70 phone QR: dynamic QR carries current IP + permanent token
 // (owner decision); the pending session below only bridges the
 // install step so one scan is enough. "remote" scope remains for
 // scoped phone clients (buttons/mouse/laser/shortcuts/update).
 static final Set<String> REMOTE_SCOPES=new HashSet<String>(Arrays.asList("remote","status","navigate","open","message","power"));
 private static final PendingPairSession pendingRemote=new PendingPairSession();
 private static volatile long remoteConnectedAtMs;
 private AgentAccess(){}
 private static SharedPreferences p(Context c){return c.getSharedPreferences(P,Context.MODE_PRIVATE);}
 static synchronized String deviceId(Context c){String id=p(c).getString("device_id",null);if(id==null){id="jarvis-"+UUID.randomUUID().toString();p(c).edit().putString("device_id",id).commit();}return id;}
 static String sha(String s){try{byte[] d=MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));StringBuilder b=new StringBuilder();for(byte x:d)b.append(String.format("%02x",x&255));return b.toString();}catch(Exception e){throw new RuntimeException(e);}}
 private static String random(int n){byte[] r=new byte[n];new SecureRandom().nextBytes(r);StringBuilder b=new StringBuilder();for(byte x:r)b.append(String.format("%02x",x&255));return b.toString();}
 static synchronized JSONObject startPairing(Context c,Collection<String> scopes)throws Exception{
  return startPairing(c,scopes,false);}
 /**
  * Codigo da tela Conectar celular: pareamento do celular dele.
  * Nasce com power no teto ofertado, mas so a funcao remote o
  * recebe no claim (recorte por funcao); DOT nao, e claim sem
  * funcao (IA) e recusado neste codigo -- IA usa o codigo dela.
  */
 static synchronized JSONObject startPhonePairing(Context c)throws Exception{
  Set<String> s=new HashSet<String>(DEFAULT_SCOPES);s.add("power");
  return startPairing(c,s,true);}
 private static synchronized JSONObject startPairing(Context c,Collection<String> scopes,boolean phone)throws Exception{
  Set<String> s=sanitize(scopes);String code=String.format("%06d",new SecureRandom().nextInt(1000000));
  long exp=System.currentTimeMillis()+5*60*1000L;
  p(c).edit().putString("pair_hash",sha(code)).putLong("pair_exp",exp).putString("pair_scopes",join(s)).putBoolean("pair_phone",phone).commit();
  JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));o.put("pairing_code",code);o.put("expires_at",exp);o.put("scopes",new JSONArray(s));
  o.put("qr_payload","jarvis://pair?device="+deviceId(c)+"&code="+code);return o;}
 static synchronized JSONObject claim(Context c,String code,String name)throws Exception{
  return claim(c,code,name,null,null,null);}
 // Pareamento por dispositivo: claim com funcao recorta escopos
 // pelo teto da funcao e pendura o cliente no dispositivo (novo ou
 // existente). Sem funcao, comportamento antigo intacto (IA).
 static synchronized JSONObject claim(Context c,String code,String name,
   String function,String pairedDeviceId,String deviceName)throws Exception{
  JSONObject o=new JSONObject();long exp=p(c).getLong("pair_exp",0);
  if(code==null||System.currentTimeMillis()>exp||!sha(code.trim()).equals(p(c).getString("pair_hash",""))){o.put("ok",false);o.put("error","invalid_or_expired_pairing_code");return o;}
  String token="jv_"+random(24);String id="ai_"+random(6);Set<String> scopes=split(p(c).getString("pair_scopes",""));
  String fn=DevicePairing.sanitizeFunction(function);
  boolean maintenanceClaim=DevicePairing.FUNCTION_MAINTENANCE.equals(fn);
  if(maintenanceClaim){
   // Rota de dono pelo Termux: o codigo mostrado na tela do
   // projetor prova presenca; so em modo dono. Modo cliente
   // nunca recebe maintenance, nem com o codigo certo.
   if(!p(c).getBoolean("pair_phone",false)||!State.isOwnerMode(c)){
    o.put("ok",false);o.put("error","maintenance_requires_owner_screen_code");return o;}
  }else if(p(c).getBoolean("pair_phone",false)
   &&!DevicePairing.FUNCTION_DOT.equals(fn)
   &&!DevicePairing.FUNCTION_REMOTE.equals(fn)){
   o.put("ok",false);o.put("error","phone_pairing_requires_function");return o;}
  if(maintenanceClaim)scopes=DevicePairing.scopeCap(fn);
  else if(fn!=null)scopes=DevicePairing.scopesForFunction(fn,scopes);
  if(p(c).getBoolean("pair_phone",false)
   &&DevicePairing.FUNCTION_REMOTE.equals(fn))scopes.add("remote");
  JSONArray clients=clients(c);JSONObject cl=new JSONObject();cl.put("id",id);cl.put("name",name==null||name.trim().isEmpty()?"AI client":name.trim().substring(0,Math.min(60,name.trim().length())));
  cl.put("token_hash",sha(token));cl.put("scopes",new JSONArray(scopes));cl.put("created_at",System.currentTimeMillis());cl.put("revoked",false);
  String devId=null;
  if(fn!=null){devId=ensureDevice(c,pairedDeviceId,deviceName);
   if(devId==null){o.put("ok",false);o.put("error","device_revoked_or_unknown");return o;}
   cl.put("device_id",devId);cl.put("function",fn);}
  clients.put(cl);
  if(devId!=null)linkFunction(c,devId,fn,id);
  p(c).edit().putString("clients",clients.toString()).remove("pair_hash").remove("pair_exp").remove("pair_scopes").remove("pair_phone").commit();
  o.put("ok",true);o.put("device_id",deviceId(c));o.put("client_id",id);o.put("token",token);o.put("scopes",new JSONArray(scopes));
  if(devId!=null){o.put("paired_device_id",devId);o.put("function",fn);}return o;}
 /** Funcao dot pareada (cliente vivo) desde o instante dado. */
 static synchronized boolean functionPairedSince(Context c,String function,long sinceMs){
  try{JSONArray a=clients(c);for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);
   if(function.equals(x.optString("function"))&&!x.optBoolean("revoked")
     &&x.optLong("created_at",0)>=sinceMs)return true;}}catch(Exception ignored){}
  return false;}
 static void beginPendingRemote(String phoneIp){beginPendingRemote(phoneIp,false);}
 static void beginPendingRemote(String phoneIp,boolean scopedOnly){
  pendingRemote.begin(phoneIp,System.currentTimeMillis(),scopedOnly);}
 static boolean pendingRemoteValidFor(String phoneIp){return pendingRemote.validFor(phoneIp,System.currentTimeMillis());}
 static boolean pendingRemoteActive(){return pendingRemote.active(System.currentTimeMillis());}
 static long remoteLastConnectedAtMs(){return Math.max(remoteConnectedAtMs,pendingRemote.lastClaimAtMs());}
 static void markRemoteConnected(String phoneIp){remoteConnectedAtMs=System.currentTimeMillis();pendingRemote.clearIf(phoneIp);}
 // First open after installing: the exact address that scanned the
 // QR claims the credential once, within ~10 min. Modo dono: a
 // credencial permanente atual, como sempre. Modo cliente
 // (31/12/2026): cliente escopado remote recem-cunhado, nunca a
 // chave-mestra.
 static synchronized JSONObject claimPendingRemote(Context c,String phoneIp)throws Exception{
  JSONObject o=new JSONObject();
  boolean scopedOnly=pendingRemote.scopedOnly();
  if(!pendingRemote.claim(phoneIp,System.currentTimeMillis())){o.put("ok",false);o.put("error","no_pending_pairing_for_this_address");return o;}
  remoteConnectedAtMs=System.currentTimeMillis();
  String mode=State.productMode(c);
  o.put("ok",true);o.put("device_id",deviceId(c));o.put("product_mode",mode);
  if(!scopedOnly&&ProductMode.pendingClaimGrantsOwnerToken(mode)){o.put("token",State.token(c));return o;}
  // Codigo do QR morre aqui: nao cunha segundo cliente via claim.
  p(c).edit().remove("pair_hash").remove("pair_exp")
   .remove("pair_scopes").remove("pair_phone").commit();
  JSONObject minted=mintScopedRemoteClient(c,"Celular");
  o.put("token",minted.optString("token"));o.put("client_id",minted.optString("client_id"));
  o.put("paired_device_id",minted.optString("paired_device_id"));
  o.put("function",DevicePairing.FUNCTION_REMOTE);
  o.put("scopes",minted.optJSONArray("scopes"));return o;}
 // Cliente escopado remote novo (modo cliente): escopos do teto
 // da funcao, sem capture/admin, revogavel por cliente/dispositivo.
 // Token bruto so na resposta; guardado so o hash.
 static synchronized JSONObject mintScopedRemoteClient(Context c,String deviceName)throws Exception{
  Set<String> scopes=ProductMode.clientRemoteScopes();
  String token="jv_"+random(24);String id="ai_"+random(6);
  String devId=ensureDevice(c,null,deviceName);
  JSONArray clients=clients(c);JSONObject cl=new JSONObject();
  cl.put("id",id);cl.put("name","Jarvis remote");
  cl.put("token_hash",sha(token));cl.put("scopes",new JSONArray(scopes));
  cl.put("created_at",System.currentTimeMillis());cl.put("revoked",false);
  cl.put("device_id",devId);cl.put("function",DevicePairing.FUNCTION_REMOTE);
  clients.put(cl);
  p(c).edit().putString("clients",clients.toString()).commit();
  linkFunction(c,devId,DevicePairing.FUNCTION_REMOTE,id);
  JSONObject o=new JSONObject();o.put("ok",true);o.put("client_id",id);
  o.put("token",token);o.put("paired_device_id",devId);
  o.put("scopes",new JSONArray(scopes));return o;}
 // Codigo de pareamento vigente confere, sem consumir: a pagina
 // de setup do QR de cliente valida presenca antes de armar a
 // sessao pendente; quem consome e o claim.
 static synchronized boolean pairCodeValid(Context c,String code){
  if(code==null)return false;
  long exp=p(c).getLong("pair_exp",0);
  return System.currentTimeMillis()<=exp
   &&sha(code.trim()).equals(p(c).getString("pair_hash",""));}
 // Clientes pareados vivos (nao revogados, dispositivo vivo).
 // Zero = primeiro uso sem controle: tela de conexao automatica.
 static synchronized int livePairedClients(Context c){
  int n=0;try{JSONArray a=clients(c);
   for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);
    if(x.optBoolean("revoked"))continue;
    // So funcao de celular conta como controle pareado; IA
    // pareada nao resolve o deadlock de primeiro uso.
    String fn=x.optString("function","");
    if(!DevicePairing.FUNCTION_REMOTE.equals(fn)
     &&!DevicePairing.FUNCTION_DOT.equals(fn))continue;
    String dev=x.optString("device_id",null);
    if(dev!=null&&deviceRevoked(c,dev))continue;
    n++;}
   // Dono ja registrado como dispositivo conta como pareado:
   // o Remote do Comandante usa a chave-mestra, sem cliente.
   if(n==0){JSONArray d=devices(c);
    for(int i=0;i<d.length();i++)
     if(!d.getJSONObject(i).optBoolean("revoked")){n=1;break;}}
  }catch(Exception ignored){}
  return n;}
 static JSONArray clients(Context c)throws Exception{return new JSONArray(p(c).getString("clients","[]"));}
 static synchronized JSONObject list(Context c)throws Exception{JSONArray a=clients(c),out=new JSONArray();for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i),y=new JSONObject(x.toString());y.remove("token_hash");out.put(y);}JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));o.put("clients",out);return o;}
 static synchronized boolean revoke(Context c,String id)throws Exception{JSONArray a=clients(c);boolean f=false;for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);if(id.equals(x.optString("id"))){x.put("revoked",true);f=true;}}if(f)p(c).edit().putString("clients",a.toString()).commit();return f;}
 static synchronized JSONObject clientFor(Context c,String token){if(token==null)return null;try{String h=sha(token);JSONArray a=clients(c);for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);if(!x.optBoolean("revoked")&&DigestApproval.digestEquals(h,x.optString("token_hash"))){
    String dev=x.optString("device_id",null);
    if(dev!=null&&deviceRevoked(c,dev))return null;
    return x;}}}catch(Exception ignored){}return null;}
 static synchronized String clientIdFor(Context c,String token){JSONObject x=clientFor(c,token);return x==null?null:x.optString("id",null);}
 static synchronized String functionFor(Context c,String token){JSONObject x=clientFor(c,token);return x==null?null:x.optString("function",null);}
 static synchronized Set<String> scopesFor(Context c,String token){JSONObject x=clientFor(c,token);if(x==null)return null;Set<String>s=new HashSet<String>();JSONArray sc=x.optJSONArray("scopes");if(sc!=null)for(int j=0;j<sc.length();j++)s.add(sc.optString(j));return s;}
 static Set<String> sanitize(Collection<String> in){Set<String>allowed=new HashSet<String>(Arrays.asList("status","navigate","open","message","capture","power"));Set<String>s=new HashSet<String>();if(in!=null)for(String x:in)if(allowed.contains(x))s.add(x);return s.isEmpty()?new HashSet<String>(DEFAULT_SCOPES):s;}
 static String scopeForAction(String a){if(a==null)return "admin";
  // Voz (v4.74): falar/parar/marcar estado = message (IA pareada com
  // message pode falar; nenhum escopo novo). voice_command entra por
  // navigate e o LanServer exige ainda o escopo de cada comando
  // (open p/ home/abrir app/musicas boas, message p/ parar de falar).
  // voice_status cai na regra _status abaixo. shell/admin negados.
  if(a.equals("voice_speak")||a.equals("voice_stop")||a.equals("voice_state"))return "message";
  if(a.equals("voice_command"))return "navigate";
  if(a.equals("volume_set"))return "navigate";
  // Acessibilidade (paridade MuseDive): ler tela = capture (digest
  // para IA pareada), agir = navigate com confirmacao de rotulo
  // sensivel no LanServer, ligar/desligar/pausar/parar = power
  // (digest; funcao remote nao e isenta nestas acoes), configurar
  // listas = admin (so dono). a11y_status cai na regra _status.
  if(a.equals("a11y_snapshot")||a.equals("a11y_screenshot"))return "capture";
  if(a.equals("a11y_action"))return "navigate";
  if(a.equals("agent_pause")||a.equals("agent_resume")||a.equals("agent_stop"))return "power";
  if(a.equals("a11y_enable")||a.equals("a11y_disable")||a.equals("a11y_pause")||a.equals("a11y_resume")||a.equals("a11y_stop"))return "power";
  if(a.equals("ping")||a.endsWith("_status")||a.equals("keyguard_status"))return "status";
  if(a.startsWith("remote_")||a.equals("key")||a.equals("text")||a.startsWith("laser_"))return "navigate";
  if(a.startsWith("open_")||a.equals("home"))return "open";if(a.equals("message")||a.equals("clear_message"))return "message";
  if(a.startsWith("capture_")||a.startsWith("ad_skip_"))return "capture";if(a.equals("standby")||a.equals("wake")||a.equals("power_off")||a.equals("screen_toggle"))return "power";
  // Rota de dono pelo Termux: instalar/atualizar o Launcher e
  // diagnostico sao maintenance, nao admin generico. Shell,
  // arquivos, captura e desinstalar seguem admin (so dono).
  if(a.equals("update_jarvis")||a.equals("install_apk")
   ||a.equals("helper_selftest")
   ||a.equals("companion_diagnostic")
   ||a.equals("launcher_update_check")
   ||a.equals("launcher_update_install")
   ||a.equals("command_pack_update")
   ||a.equals("launcher_update_rollback"))return "maintenance";
  if(a.startsWith("bluetooth_")||a.startsWith("companion_")||a.startsWith("hud_"))return "remote";
  return "admin";}
 static String scopeForRoute(String method,String path){
  // Pareamento por dispositivo: enroll/register exigem escopo
  // remote (ou dono); listar/revogar dispositivo e admin (dono).
  if(path.equals("/pair/device/enroll")||path.equals("/pair/device/register"))return "remote";
  if(path.equals("/pair/devices")||path.equals("/pair/device/revoke"))return "admin";
  if(path.equals("/upload"))return "maintenance";
  if(path.equals("/remote/version")||path.equals("/remote/apk"))return "remote";if(path.equals("/status")||path.equals("/apps")||path.equals("/command-pack"))return "status";if(path.startsWith("/capture")||path.equals("/stream.mjpg")||path.equals("/viewer"))return "capture";
  // Voz v4.75: presenca/fila/audio/done do Remote = message (o
  // escopo remote do celular implica message; IA pareada idem).
  if(path.startsWith("/voice/"))return "message";
  if(path.startsWith("/laser"))return "navigate";if(path.equals("/cmd"))return "cmd";return "admin";}
 static boolean allowed(Set<String> scopes,String need){if(scopes==null||need==null)return false;if(scopes.contains(need))return true;
  // The phone "remote" scope implies the navigation family it needs.
  return scopes.contains("remote")&&("navigate".equals(need)||"open".equals(need)||"status".equals(need)||"message".equals(need));}
 private static String join(Set<String>s){StringBuilder b=new StringBuilder();for(String x:s){if(b.length()>0)b.append(',');b.append(x);}return b.toString();}
 private static Set<String> split(String s){Set<String>o=new HashSet<String>();if(s!=null)for(String x:s.split(","))if(!x.isEmpty())o.add(x);return o;}


 // --- Pareamento por dispositivo (29/12/2026) -----------------
 // Um dispositivo (o celular) pareia uma vez; funcoes (remote,
 // dot, futuras) vivem sob ele, cada uma com cliente/escopo
 // proprios. Revogar o dispositivo revoga todas as funcoes.
 // Credencial por funcao porque apps Android nao compartilham
 // cofre; a identidade e a revogacao sao do dispositivo, e
 // funcao nova e autorizada por quem ja esta pareado nele, sem
 // segundo codigo. Token bruto nunca e guardado, so hash.
 static JSONArray devices(Context c)throws Exception{return new JSONArray(p(c).getString("devices","[]"));}
 private static void saveDevices(Context c,JSONArray d){p(c).edit().putString("devices",d.toString()).commit();}
 static synchronized boolean deviceRevoked(Context c,String devId){
  try{JSONArray d=devices(c);for(int i=0;i<d.length();i++){JSONObject x=d.getJSONObject(i);
   if(devId.equals(x.optString("id")))return x.optBoolean("revoked");}}catch(Exception ignored){}
  return true;}
 /** Dispositivo existente nao revogado, ou novo; null se pedido revogado/desconhecido. */
 static synchronized String ensureDevice(Context c,String pairedDeviceId,String deviceName)throws Exception{
  JSONArray d=devices(c);
  if(pairedDeviceId!=null&&!pairedDeviceId.trim().isEmpty()){
   for(int i=0;i<d.length();i++){JSONObject x=d.getJSONObject(i);
    if(pairedDeviceId.trim().equals(x.optString("id")))
     return x.optBoolean("revoked")?null:x.optString("id");}
   return null;}
  String id="dev_"+random(8);JSONObject dev=new JSONObject();
  dev.put("id",id);dev.put("name",DevicePairing.sanitizeDeviceName(deviceName));
  dev.put("created_at",System.currentTimeMillis());dev.put("revoked",false);
  dev.put("functions",new JSONObject());d.put(dev);saveDevices(c,d);return id;}
 private static void linkFunction(Context c,String devId,String function,String clientId)throws Exception{
  JSONArray d=devices(c);
  for(int i=0;i<d.length();i++){JSONObject x=d.getJSONObject(i);
   if(devId.equals(x.optString("id"))){
    JSONObject fns=x.optJSONObject("functions");if(fns==null)fns=new JSONObject();
    JSONObject f=new JSONObject();f.put("client_id",clientId);
    f.put("linked_at",System.currentTimeMillis());fns.put(function,f);
    x.put("functions",fns);x.put("last_seen_at",System.currentTimeMillis());}}
  saveDevices(c,d);}
 /**
  * Migracao sem quebrar: o Remote ja pareado (token do dono) vira
  * a funcao remote do dispositivo. Nenhuma credencial muda; o
  * registro so passa a existir. Idempotente por nome+funcao.
  */
 static synchronized JSONObject registerOwnerDevice(Context c,String deviceName,String function)throws Exception{
  String fn=DevicePairing.sanitizeFunction(function);
  if(fn==null)fn=DevicePairing.FUNCTION_REMOTE;
  JSONArray d=devices(c);
  for(int i=0;i<d.length();i++){JSONObject x=d.getJSONObject(i);
   JSONObject fns=x.optJSONObject("functions");
   if(!x.optBoolean("revoked")&&fns!=null&&fns.has(fn)
     &&"owner".equals(fns.getJSONObject(fn).optString("client_id"))){
    JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));
    o.put("paired_device_id",x.optString("id"));o.put("function",fn);
    o.put("already_registered",true);return o;}}
  String devId=ensureDevice(c,null,deviceName);
  linkFunction(c,devId,fn,"owner");
  JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));
  o.put("paired_device_id",devId);o.put("function",fn);return o;}
 /**
  * Funcao nova autorizada por quem ja esta pareado neste
  * dispositivo (dono ou escopo remote), sem codigo de 6 digitos.
  * Reenroll da mesma funcao revoga o cliente anterior dela.
  */
 static synchronized JSONObject enrollFunction(Context c,boolean owner,String authorizerToken,
   String pairedDeviceId,String deviceName,String function,String clientName)throws Exception{
  JSONObject o=new JSONObject();
  String fn=DevicePairing.sanitizeFunction(function);
  if(fn==null){o.put("ok",false);o.put("error","invalid_function");return o;}
  Set<String> authScopes=owner?null:scopesFor(c,authorizerToken);
  if(!DevicePairing.canAuthorizeFunction(owner,authScopes,fn)){
   o.put("ok",false);o.put("error","authorizer_cannot_enroll");return o;}
  // Cliente autorizador precisa ser do mesmo dispositivo, salvo dono.
  String devId=pairedDeviceId;
  if(!owner){
   JSONObject auth=clientFor(c,authorizerToken);
   String authDev=auth==null?null:auth.optString("device_id",null);
   if(authDev==null){o.put("ok",false);o.put("error","authorizer_not_device_paired");return o;}
   if(devId!=null&&!devId.trim().isEmpty()&&!authDev.equals(devId.trim())){
    o.put("ok",false);o.put("error","device_mismatch");return o;}
   devId=authDev;}
  if(devId==null||devId.trim().isEmpty()){
   JSONObject reg=registerOwnerDevice(c,deviceName,DevicePairing.FUNCTION_REMOTE);
   devId=reg.optString("paired_device_id");}
  String ensured=ensureDevice(c,devId,deviceName);
  if(ensured==null){o.put("ok",false);o.put("error","device_revoked_or_unknown");return o;}
  Set<String> scopes=DevicePairing.scopesForFunction(fn,null);
  String token="jv_"+random(24);String id="ai_"+random(6);
  JSONArray clients=clients(c);
  String authorizerId=owner?null:clientIdFor(c,authorizerToken);
  for(int i=0;i<clients.length();i++){JSONObject x=clients.getJSONObject(i);
   // Reenroll da mesma funcao nao revoga quem autorizou (o Remote
   // separado autorizando o controle interno nao pode se matar).
   if(ensured.equals(x.optString("device_id"))&&fn.equals(x.optString("function"))
    &&!x.optString("id").equals(authorizerId))
    x.put("revoked",true);}
  JSONObject cl=new JSONObject();cl.put("id",id);
  cl.put("name",clientName==null||clientName.trim().isEmpty()?"Jarvis "+fn
    :clientName.trim().substring(0,Math.min(60,clientName.trim().length())));
  cl.put("token_hash",sha(token));cl.put("scopes",new JSONArray(scopes));
  cl.put("created_at",System.currentTimeMillis());cl.put("revoked",false);
  cl.put("device_id",ensured);cl.put("function",fn);clients.put(cl);
  p(c).edit().putString("clients",clients.toString()).commit();
  linkFunction(c,ensured,fn,id);
  o.put("ok",true);o.put("device_id",deviceId(c));o.put("paired_device_id",ensured);
  o.put("client_id",id);o.put("token",token);o.put("function",fn);
  o.put("scopes",new JSONArray(scopes));return o;}
 static synchronized JSONObject listDevices(Context c)throws Exception{
  JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));
  o.put("devices",devices(c));return o;}
 /** Revogacao unica: dispositivo e todas as funcoes dele. */
 static synchronized boolean revokeDevice(Context c,String devId)throws Exception{
  if(devId==null)return false;
  JSONArray d=devices(c);boolean found=false;
  for(int i=0;i<d.length();i++){JSONObject x=d.getJSONObject(i);
   if(devId.equals(x.optString("id"))){x.put("revoked",true);found=true;}}
  if(!found)return false;
  saveDevices(c,d);
  JSONArray clients=clients(c);
  for(int i=0;i<clients.length();i++){JSONObject x=clients.getJSONObject(i);
   if(devId.equals(x.optString("device_id")))x.put("revoked",true);}
  p(c).edit().putString("clients",clients.toString()).commit();
  return true;}

 // Cliente maintenance vivo: substituta provada da rota de
 // dono para a guarda do bootstrap (OwnerRouteGuard).
 static synchronized boolean liveMaintenanceClient(Context c){
  try{JSONArray a=clients(c);
   for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);
    if(x.optBoolean("revoked"))continue;
    if(!DevicePairing.FUNCTION_MAINTENANCE.equals(x.optString("function")))continue;
    String dev=x.optString("device_id",null);
    if(dev!=null&&deviceRevoked(c,dev))continue;
    return true;}}catch(Exception ignored){}
  return false;}
 // Trace da rota de dono: acao, resultado e latencia, sem
 // argumentos, sem token, sem conteudo. Ultimos 50.
 static synchronized void recordMaintenanceTrace(Context c,String action,boolean ok,String error,long latencyMs){
  try{JSONArray a=new JSONArray(p(c).getString("maintenance_trace","[]"));
   JSONObject x=new JSONObject();x.put("at",System.currentTimeMillis());
   x.put("action",action==null?"":action);x.put("ok",ok);
   if(error!=null&&!error.isEmpty())x.put("error",error);
   x.put("latency_ms",latencyMs);a.put(x);
   while(a.length()>50)a.remove(0);
   p(c).edit().putString("maintenance_trace",a.toString()).commit();
  }catch(Exception ignored){}}
 static synchronized JSONArray maintenanceTraceTail(Context c,int max){
  try{JSONArray a=new JSONArray(p(c).getString("maintenance_trace","[]"));
   JSONArray out=new JSONArray();
   for(int i=Math.max(0,a.length()-max);i<a.length();i++)out.put(a.get(i));
   return out;}catch(Exception e){return new JSONArray();}}

 // --- Digest approvals for sensitive scopes (capture/power) -------
 // The owner issues an approval for one exact call (action +
 // arguments digest, <=5 min, single use). A paired AI presenting a
 // sensitive scope must present the approval_id and the exact same
 // arguments; any change is a different digest and is denied without
 // consuming the approval. Only digests are stored, never arguments
 // or tokens. Owner token and phone "remote" scope are unaffected:
 // buttons/navigate/open/message/status never need an approval.
 static synchronized JSONObject issueDigestApproval(Context c,String clientId,String action,Map<String,Object> arguments,long ttlMs)throws Exception{
  JSONObject o=new JSONObject();long now=System.currentTimeMillis();
  if(clientId==null||action==null||action.trim().isEmpty()){o.put("ok",false);o.put("error","client_id_and_action_required");return o;}
  if(ttlMs<=0||ttlMs>DigestApproval.MAX_TTL_MS){o.put("ok",false);o.put("error","ttl_out_of_range");return o;}
  boolean known=false;JSONArray cs=clients(c);
  for(int i=0;i<cs.length();i++){JSONObject x=cs.getJSONObject(i);if(clientId.equals(x.optString("id"))&&!x.optBoolean("revoked"))known=true;}
  if(!known){o.put("ok",false);o.put("error","unknown_or_revoked_client");return o;}
  String id="ap_"+random(6);String digest;
  try{digest=DigestApproval.argumentsDigest(action,arguments);}
  catch(Exception e){o.put("ok",false);o.put("error","arguments_not_canonical");return o;}
  JSONArray kept=new JSONArray();JSONArray old=digestApprovals(c);
  for(int i=0;i<old.length();i++){JSONObject x=old.getJSONObject(i);if(!x.optBoolean("consumed")&&x.optLong("expires_at",0)>now)kept.put(x);}
  JSONObject rec=new JSONObject();rec.put("id",id);rec.put("client_id",clientId);rec.put("action",action);
  rec.put("arguments_digest",digest);rec.put("approved_at",now);rec.put("expires_at",now+ttlMs);rec.put("consumed",false);
  kept.put(rec);p(c).edit().putString("digest_approvals",kept.toString()).commit();
  o.put("ok",true);o.put("approval_id",id);o.put("client_id",clientId);o.put("action",action);
  o.put("arguments_digest",digest);o.put("expires_at",now+ttlMs);return o;}
 static JSONArray digestApprovals(Context c)throws Exception{return new JSONArray(p(c).getString("digest_approvals","[]"));}
 /** Verify + consume atomically; returns "ok" or a denial reason. */
 static synchronized String verifyAndConsumeDigestApproval(Context c,String clientId,String action,Map<String,Object> arguments,String approvalId){
  try{
   if(clientId==null)return "approval_missing";
   if(approvalId==null||approvalId.trim().isEmpty())return "approval_missing";
   JSONArray a=digestApprovals(c);long now=System.currentTimeMillis();
   for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);
    if(!approvalId.equals(x.optString("id")))continue;
    if(!clientId.equals(x.optString("client_id")))return "approval_client_mismatch";
    String reason=DigestApproval.verify(x.optString("action",null),x.optString("arguments_digest",null),
      x.optLong("approved_at",0),x.optLong("expires_at",0),x.optBoolean("consumed"),action,arguments,now);
    if(!"ok".equals(reason))return reason;
    x.put("consumed",true);p(c).edit().putString("digest_approvals",a.toString()).commit();
    return "ok";}
   return "approval_missing";
  }catch(Exception e){return "approval_malformed";}}
 /** org.json value -> plain Map/List/scalar for canonical digesting. */
 static Object toPlain(Object v)throws Exception{
  if(v==null||v==JSONObject.NULL)return null;
  if(v instanceof JSONObject){JSONObject o=(JSONObject)v;Map<String,Object>m=new LinkedHashMap<String,Object>();
   Iterator<String> it=o.keys();while(it.hasNext()){String k=it.next();m.put(k,toPlain(o.opt(k)));}return m;}
  if(v instanceof JSONArray){JSONArray a=(JSONArray)v;List<Object>l=new ArrayList<Object>();
   for(int i=0;i<a.length();i++)l.add(toPlain(a.opt(i)));return l;}
  return v;}
 @SuppressWarnings("unchecked")
 static Map<String,Object> argumentsOf(JSONObject body,String excludeKey)throws Exception{
  Map<String,Object>m=new LinkedHashMap<String,Object>();if(body==null)return m;
  Iterator<String> it=body.keys();while(it.hasNext()){String k=it.next();
   if(excludeKey!=null&&excludeKey.equals(k))continue;m.put(k,toPlain(body.opt(k)));}return m;}
}
