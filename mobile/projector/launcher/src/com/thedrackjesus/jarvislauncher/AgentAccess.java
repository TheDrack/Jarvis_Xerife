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
 static final Set<String> REMOTE_SCOPES=new HashSet<String>(Arrays.asList("remote","status","navigate","open","message"));
 private static final PendingPairSession pendingRemote=new PendingPairSession();
 private static volatile long remoteConnectedAtMs;
 private AgentAccess(){}
 private static SharedPreferences p(Context c){return c.getSharedPreferences(P,Context.MODE_PRIVATE);}
 static synchronized String deviceId(Context c){String id=p(c).getString("device_id",null);if(id==null){id="jarvis-"+UUID.randomUUID().toString();p(c).edit().putString("device_id",id).commit();}return id;}
 static String sha(String s){try{byte[] d=MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));StringBuilder b=new StringBuilder();for(byte x:d)b.append(String.format("%02x",x&255));return b.toString();}catch(Exception e){throw new RuntimeException(e);}}
 private static String random(int n){byte[] r=new byte[n];new SecureRandom().nextBytes(r);StringBuilder b=new StringBuilder();for(byte x:r)b.append(String.format("%02x",x&255));return b.toString();}
 static synchronized JSONObject startPairing(Context c,Collection<String> scopes)throws Exception{
  Set<String> s=sanitize(scopes);String code=String.format("%06d",new SecureRandom().nextInt(1000000));
  long exp=System.currentTimeMillis()+5*60*1000L;
  p(c).edit().putString("pair_hash",sha(code)).putLong("pair_exp",exp).putString("pair_scopes",join(s)).commit();
  JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));o.put("pairing_code",code);o.put("expires_at",exp);o.put("scopes",new JSONArray(s));
  o.put("qr_payload","jarvis://pair?device="+deviceId(c)+"&code="+code);return o;}
 static synchronized JSONObject claim(Context c,String code,String name)throws Exception{
  JSONObject o=new JSONObject();long exp=p(c).getLong("pair_exp",0);
  if(code==null||System.currentTimeMillis()>exp||!sha(code.trim()).equals(p(c).getString("pair_hash",""))){o.put("ok",false);o.put("error","invalid_or_expired_pairing_code");return o;}
  String token="jv_"+random(24);String id="ai_"+random(6);Set<String> scopes=split(p(c).getString("pair_scopes",""));
  JSONArray clients=clients(c);JSONObject cl=new JSONObject();cl.put("id",id);cl.put("name",name==null||name.trim().isEmpty()?"AI client":name.trim().substring(0,Math.min(60,name.trim().length())));
  cl.put("token_hash",sha(token));cl.put("scopes",new JSONArray(scopes));cl.put("created_at",System.currentTimeMillis());cl.put("revoked",false);clients.put(cl);
  p(c).edit().putString("clients",clients.toString()).remove("pair_hash").remove("pair_exp").remove("pair_scopes").commit();
  o.put("ok",true);o.put("device_id",deviceId(c));o.put("client_id",id);o.put("token",token);o.put("scopes",new JSONArray(scopes));return o;}
 static void beginPendingRemote(String phoneIp){pendingRemote.begin(phoneIp,System.currentTimeMillis());}
 static boolean pendingRemoteValidFor(String phoneIp){return pendingRemote.validFor(phoneIp,System.currentTimeMillis());}
 static boolean pendingRemoteActive(){return pendingRemote.active(System.currentTimeMillis());}
 static long remoteLastConnectedAtMs(){return Math.max(remoteConnectedAtMs,pendingRemote.lastClaimAtMs());}
 static void markRemoteConnected(String phoneIp){remoteConnectedAtMs=System.currentTimeMillis();pendingRemote.clearIf(phoneIp);}
 // First open after installing: the exact address that scanned the
 // QR claims the CURRENT permanent credential, once, within ~10 min.
 static synchronized JSONObject claimPendingRemote(Context c,String phoneIp)throws Exception{
  JSONObject o=new JSONObject();
  if(!pendingRemote.claim(phoneIp,System.currentTimeMillis())){o.put("ok",false);o.put("error","no_pending_pairing_for_this_address");return o;}
  remoteConnectedAtMs=System.currentTimeMillis();
  o.put("ok",true);o.put("device_id",deviceId(c));o.put("token",State.token(c));return o;}
 static JSONArray clients(Context c)throws Exception{return new JSONArray(p(c).getString("clients","[]"));}
 static synchronized JSONObject list(Context c)throws Exception{JSONArray a=clients(c),out=new JSONArray();for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i),y=new JSONObject(x.toString());y.remove("token_hash");out.put(y);}JSONObject o=new JSONObject();o.put("ok",true);o.put("device_id",deviceId(c));o.put("clients",out);return o;}
 static synchronized boolean revoke(Context c,String id)throws Exception{JSONArray a=clients(c);boolean f=false;for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);if(id.equals(x.optString("id"))){x.put("revoked",true);f=true;}}if(f)p(c).edit().putString("clients",a.toString()).commit();return f;}
 static synchronized JSONObject clientFor(Context c,String token){if(token==null)return null;try{String h=sha(token);JSONArray a=clients(c);for(int i=0;i<a.length();i++){JSONObject x=a.getJSONObject(i);if(!x.optBoolean("revoked")&&DigestApproval.digestEquals(h,x.optString("token_hash")))return x;}}catch(Exception ignored){}return null;}
 static synchronized String clientIdFor(Context c,String token){JSONObject x=clientFor(c,token);return x==null?null:x.optString("id",null);}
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
  if(a.equals("ping")||a.endsWith("_status")||a.equals("keyguard_status"))return "status";
  if(a.startsWith("remote_")||a.equals("key")||a.equals("text")||a.startsWith("laser_"))return "navigate";
  if(a.startsWith("open_")||a.equals("home"))return "open";if(a.equals("message")||a.equals("clear_message"))return "message";
  if(a.startsWith("capture_")||a.startsWith("ad_skip_"))return "capture";if(a.equals("standby")||a.equals("wake"))return "power";
  if(a.startsWith("bluetooth_")||a.startsWith("companion_")||a.startsWith("hud_"))return "remote";return "admin";}
 static String scopeForRoute(String method,String path){if(path.equals("/remote/version")||path.equals("/remote/apk"))return "remote";if(path.equals("/status")||path.equals("/apps"))return "status";if(path.startsWith("/capture")||path.equals("/stream.mjpg")||path.equals("/viewer"))return "capture";
  // Voz v4.75: presenca/fila/audio/done do Remote = message (o
  // escopo remote do celular implica message; IA pareada idem).
  if(path.startsWith("/voice/"))return "message";
  if(path.startsWith("/laser"))return "navigate";if(path.equals("/cmd"))return "cmd";return "admin";}
 static boolean allowed(Set<String> scopes,String need){if(scopes==null||need==null)return false;if(scopes.contains(need))return true;
  // The phone "remote" scope implies the navigation family it needs.
  return scopes.contains("remote")&&("navigate".equals(need)||"open".equals(need)||"status".equals(need)||"message".equals(need));}
 private static String join(Set<String>s){StringBuilder b=new StringBuilder();for(String x:s){if(b.length()>0)b.append(',');b.append(x);}return b.toString();}
 private static Set<String> split(String s){Set<String>o=new HashSet<String>();if(s!=null)for(String x:s.split(","))if(!x.isEmpty())o.add(x);return o;}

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
