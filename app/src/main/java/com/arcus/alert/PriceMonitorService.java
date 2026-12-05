package com.arcus.alert;
import android.app.*;import android.content.*;import android.net.Uri;import android.os.*;import android.media.*;import android.graphics.*;import android.graphics.drawable.Drawable;import org.json.*;import java.net.*;import java.io.*;import java.util.*;import java.util.concurrent.*;
public class PriceMonitorService extends Service{
static final String ALERT_CHANNEL="arcus_alert_notifications_v2",SERVICE_CHANNEL="arcus_monitor_status_v2",PREF="arcus_native";ScheduledExecutorService executor;final Set<String> activeHits= new HashSet<>();MediaPlayer alarmPlayer;final Handler mainHandler=new Handler(Looper.getMainLooper());final Runnable autoStop=()->stopAlarmSound();long lastMarketStatsFetch=0;String cachedMarketStats="{}";long binanceBadUntil=0,okxBadUntil=0;
public void onCreate(){super.onCreate();createChannels();startForeground(41,buildService("Watching prices - 1-second refresh"));executor=Executors.newSingleThreadScheduledExecutor();executor.scheduleWithFixedDelay(this::checkPrices,0,1,TimeUnit.SECONDS);}
public int onStartCommand(Intent i,int f,int id){if(i!=null&&"STOP_ALERT_SOUND".equals(i.getAction())){stopAlarmSound();return START_STICKY;}return START_STICKY;}public IBinder onBind(Intent i){return null;}
void createChannels(){NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);if(Build.VERSION.SDK_INT>=26){NotificationChannel s=new NotificationChannel(SERVICE_CHANNEL,"Background monitoring (silent)",NotificationManager.IMPORTANCE_MIN);s.setSound(null,null);s.setShowBadge(false);s.setLockscreenVisibility(Notification.VISIBILITY_SECRET);nm.createNotificationChannel(s);NotificationChannel a=new NotificationChannel(ALERT_CHANNEL,"Price alerts",NotificationManager.IMPORTANCE_HIGH);a.setDescription("Important price level alerts");a.enableVibration(true);a.setSound(null,null);a.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);nm.createNotificationChannel(a);}}
Bitmap notificationLogo(){try{Drawable d=getDrawable(R.drawable.arcus_logo);int size=144;Bitmap bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(bitmap);d.setBounds(0,0,size,size);d.draw(canvas);return bitmap;}catch(Exception e){return null;}}
Notification buildService(String s){Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,SERVICE_CHANNEL):new Notification.Builder(this);return b.setContentTitle("Monitoring active").setContentText(" ").setShowWhen(false).setOngoing(true).setOnlyAlertOnce(true).setSmallIcon(android.R.drawable.stat_notify_sync_noanim).build();}
JSONArray levels(){try{return new JSONArray(getSharedPreferences(PREF,0).getString("levels","[]"));}catch(Exception e){return new JSONArray();}}
void checkPrices(){
HttpURLConnection c=null;
try{
c=(HttpURLConnection)new URL("https://api.arcus.xyz/v1/prices").openConnection();c.setConnectTimeout(5000);c.setReadTimeout(5000);c.setUseCaches(false);c.setRequestProperty("Accept","application/json");
InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[16384];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);
JSONObject d=new JSONObject(out.toString("UTF-8"));
refresh24hStats(d);
getSharedPreferences(PREF,0).edit().putString("markets_json",d.toString()).putLong("markets_updated",System.currentTimeMillis()).remove("monitor_error").apply();
JSONArray a=levels();JSONArray remaining=new JSONArray();
int activeCount=0;for(int i=0;i<a.length();i++){JSONObject l2=a.optJSONObject(i);if(l2!=null&&l2.optBoolean("enabled",true))activeCount++;}
Map<String,Double> cryptoCache=new HashMap<>();
for(int i=0;i<a.length();i++){
JSONObject l=a.optJSONObject(i);
if(l==null)continue;
if(!l.optBoolean("enabled",true)){remaining.put(l);continue;}
String sym=l.optString("symbol").toUpperCase(Locale.ROOT);
double target=l.optDouble("price",0);
int mode=l.optInt("mode",0);
String dir=l.optString("dir","");
double price=-1;
if(isCryptoSymbol(sym)){
int ci=sym.indexOf(':');
String ex=sym.substring(0,ci);
String s=sym.substring(ci+1);
Double cached=cryptoCache.get(sym);
if(cached!=null)price=cached;
else{
price=fetchCryptoPrice(ex,s);
if(price<=0){
String base=baseAsset(s);
JSONObject arcusItem=find(d,base+"-USD");
if(arcusItem!=null){Object raw=arcusItem.has("markPrice")&&!arcusItem.isNull("markPrice")?arcusItem.opt("markPrice"):arcusItem.opt("oraclePrice");if(raw!=null){try{price=Double.parseDouble(raw.toString());}catch(Exception ignored2){}}}
}
cryptoCache.put(sym,price);
}
}else{
JSONObject item=find(d,sym);
if(item!=null){Object raw=item.has("markPrice")&&!item.isNull("markPrice")?item.opt("markPrice"):item.opt("oraclePrice");if(raw!=null)price=Double.parseDouble(raw.toString());}
}
if(price<=0){remaining.put(l);continue;}
String key=sym+"|"+target+"|"+mode+"|"+l.optLong("created");
String pk="prev:"+key;
String old=getSharedPreferences(PREF,0).getString(pk,"");
boolean hit=false;
if(mode==2){double pct=l.optDouble("nearPct",0.1);if(target>0)hit=Math.abs(price-target)/target*100<=pct;}
else if(mode==0||mode==1){
boolean up=false,down=false;
if(!old.isEmpty()){double prev=Double.parseDouble(old);up=prev<target&&price>=target;down=prev>target&&price<=target;}
boolean crossed;
if("above".equalsIgnoreCase(dir))crossed=up;
else if("below".equalsIgnoreCase(dir))crossed=down;
else crossed=up||down;
hit=crossed||(old.isEmpty()&&Double.compare(price,target)==0);
}
getSharedPreferences(PREF,0).edit().putString(pk,Double.toString(price)).apply();
if(hit&&activeHits.add(key)){alert(sym,target,price,dir,l.optString("message",""));try{FirebaseSync.markFired(FirebaseSync.levelId(l));}catch(Exception ignored){}}else{remaining.put(l);}
if(!hit)activeHits.remove(key);
}
StringBuilder cstat=new StringBuilder();for(String k:cryptoCache.keySet()){if(cstat.length()>0)cstat.append(" ");cstat.append(k).append("=").append(cryptoCache.get(k)>0?fmtNum(cryptoCache.get(k)):"ERR");}
getSharedPreferences(PREF,0).edit().putString("crypto_status",cstat.toString()).putLong("crypto_updated",System.currentTimeMillis()).apply();
if(remaining.length()!=a.length()){getSharedPreferences(PREF,0).edit().putString("levels",remaining.toString()).apply();FirebaseSync.syncNow();}
((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(41,buildService("Monitoring "+a.length()+" alerts - 1-second checks"));
try{FirebaseSync.ping(activeCount);}catch(Exception ignored){}
}catch(Exception e){getSharedPreferences(PREF,0).edit().putString("monitor_error",e.getClass().getSimpleName()+": "+e.getMessage()).apply();}finally{if(c!=null)c.disconnect();}
}
void refresh24hStats(JSONObject prices){
long now=System.currentTimeMillis();
if(now-lastMarketStatsFetch>30000){
HttpURLConnection m=null;
try{
m=(HttpURLConnection)new URL("https://api.arcus.xyz/v1/markets").openConnection();m.setConnectTimeout(5000);m.setReadTimeout(5000);m.setUseCaches(false);m.setRequestProperty("Accept","application/json");
InputStream in=m.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);
JSONObject response=new JSONObject(out.toString("UTF-8"));JSONArray markets=response.optJSONArray("markets");JSONObject stats=new JSONObject();
if(markets!=null)for(int i=0;i<markets.length();i++){JSONObject item=markets.optJSONObject(i);if(item==null)continue;String symbol=item.optString("marketDisplayName","");if(symbol.isEmpty()||!item.has("priceChange24h"))continue;try{double fractional=Double.parseDouble(item.get("priceChange24h").toString());stats.put(symbol,fractional*100.0);}catch(Exception ignored){}}
cachedMarketStats=stats.toString();lastMarketStatsFetch=now;getSharedPreferences(PREF,0).edit().putString("market_change_24h",cachedMarketStats).apply();
}catch(Exception ignored){lastMarketStatsFetch=now;}finally{if(m!=null)m.disconnect();}
}
try{
JSONObject stats=new JSONObject(getSharedPreferences(PREF,0).getString("market_change_24h",cachedMarketStats));
Iterator<String> it=stats.keys();while(it.hasNext()){String symbol=it.next();JSONObject item=find(prices,symbol);if(item!=null)item.put("changePercent24h",stats.getDouble(symbol));}
}catch(Exception ignored){}
}
JSONObject find(JSONObject d,String symbol){Iterator<String> it=d.keys();while(it.hasNext()){String key=it.next();JSONObject o=d.optJSONObject(key);if(o!=null&&(symbol.equalsIgnoreCase(key)||symbol.equalsIgnoreCase(o.optString("marketDisplayName"))||symbol.equalsIgnoreCase(o.optString("symbol"))||symbol.equalsIgnoreCase(o.optString("marketId"))))return o;}return null;}
static boolean isCryptoSymbol(String s){if(s==null)return false;String u=s.toUpperCase(Locale.ROOT);int i=u.indexOf(':');if(i<0)return false;String ex=u.substring(0,i);return ex.equals("BINANCE")||ex.equals("OKX")||ex.equals("ARCUS");}
static String baseAsset(String s){String u=s.toUpperCase(Locale.ROOT);int dash=u.indexOf('-');if(dash>0)return u.substring(0,dash);String[] q={"USDT","FDUSD","USDC","TUSD","BUSD","USD","BTC","ETH","BNB","SOL","EUR","TRY","BRL"};for(String x:q){if(u.endsWith(x)&&u.length()>x.length())return u.substring(0,u.length()-x.length());}return u;}
double fetchCryptoPrice(String ex,String sym){
long now=System.currentTimeMillis();
if("BINANCE".equalsIgnoreCase(ex)){
// If the primary source was failing recently, skip its 12s of timeouts and let the
// caller use the arcus.xyz price (already fetched each cycle) instead.
if(now<binanceBadUntil)return -1;
double p=-1;
String[] hosts={"https://data-api.binance.vision","https://api.binance.com","https://api1.binance.com"};
for(String host:hosts){
try{
String body=httpGet(host+"/api/v3/ticker/price?symbol="+java.net.URLEncoder.encode(sym,"UTF-8"));
if(body==null)continue;
p=new JSONObject(body).optDouble("price",-1);
if(p>0)break;
}catch(Exception ignored){}
}
if(p<=0)binanceBadUntil=now+120000;
return p;
}else if("OKX".equalsIgnoreCase(ex)){
if(now<okxBadUntil)return -1;
double p=-1;
String[] hosts={"https://www.okx.com","https://aws.okx.com"};
for(String host:hosts){
try{
String body=httpGet(host+"/api/v5/market/ticker?instId="+java.net.URLEncoder.encode(sym,"UTF-8"));
if(body==null)continue;
JSONObject o=new JSONObject(body);
if(!"0".equals(o.optString("code")))continue;
JSONArray arr=o.optJSONArray("data");
if(arr==null||arr.length()==0)continue;
JSONObject t=arr.optJSONObject(0);
if(t==null)continue;
p=t.optDouble("last",-1);
if(p>0)break;
}catch(Exception ignored){}
}
if(p<=0)okxBadUntil=now+120000;
return p;
}
return -1;
}
String httpGet(String url){
HttpURLConnection c=null;
try{
c=(HttpURLConnection)new URL(url).openConnection();c.setConnectTimeout(4000);c.setReadTimeout(4000);c.setUseCaches(false);c.setRequestProperty("Accept","application/json");
int code=c.getResponseCode();
InputStream in=(code>=200&&code<300)?c.getInputStream():c.getErrorStream();
if(in==null)return null;
ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[8192];int n;
while((n=in.read(buf))!=-1)out.write(buf,0,n);
return new String(out.toByteArray(),"UTF-8");
}catch(Exception e){return null;}finally{if(c!=null)c.disconnect();}
}
static String fmtNum(double v){
if(v==0)return "0";
double a=Math.abs(v);
if(a>=1000)return String.format(Locale.US,"%,.2f",v);
if(a>=1)return String.format(Locale.US,"%,.4f",v);
if(a>=0.01)return String.format(Locale.US,"%,.6f",v);
return String.format(Locale.US,"%.8f",v);
}
static final java.util.HashMap<Integer,Long> ALERT_NOTIFICATIONS=new java.util.HashMap<>();
/** Removes earlier alert notifications (older than ageMs) so only the newest alert is on screen. */
static void cancelOldAlertNotifications(android.content.Context c,long ageMs){NotificationManager m=(NotificationManager)c.getSystemService(NOTIFICATION_SERVICE);long now=System.currentTimeMillis();synchronized(ALERT_NOTIFICATIONS){java.util.Iterator<java.util.Map.Entry<Integer,Long>> it=ALERT_NOTIFICATIONS.entrySet().iterator();while(it.hasNext()){java.util.Map.Entry<Integer,Long> e=it.next();if(now-e.getValue()>=ageMs){m.cancel(e.getKey());it.remove();}}}}
void alert(String sym,double target,double price,String dir,String msg){
String direction="above".equalsIgnoreCase(dir)?"up":("below".equalsIgnoreCase(dir)?"down":"cross");
String body=sym+" "+direction+" "+fmtNum(target)+" - now "+fmtNum(price);
if(msg!=null&&!msg.trim().isEmpty())body=body+" - "+msg.trim();
String key=sym+"|"+target+"|"+System.currentTimeMillis();
int notificationId=10000+(key.hashCode()&0x3fffffff);
Intent openIntent=new Intent(this,MainActivity.class);openIntent.putExtra("open_chart_alert",true);openIntent.putExtra("alert_symbol",sym);openIntent.putExtra("alert_target",target);openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
int flags=PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=23?PendingIntent.FLAG_IMMUTABLE:0);
PendingIntent contentPending=PendingIntent.getActivity(this,notificationId,openIntent,flags);
Intent stopIntent=new Intent(this,PriceMonitorService.class);stopIntent.setAction("STOP_ALERT_SOUND");
PendingIntent stopPending=PendingIntent.getService(this,notificationId,stopIntent,flags);
Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,ALERT_CHANNEL):new Notification.Builder(this);
b.setContentTitle(sym+" "+direction+" "+fmtNum(target)).setContentText("now "+fmtNum(price))
.setStyle(new Notification.BigTextStyle().bigText("PRICE ALERT\n"+body)).setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setLargeIcon(notificationLogo()).setColor(Color.rgb(0,220,210))
.setContentIntent(contentPending).setAutoCancel(true).setOngoing(false).setPriority(Notification.PRIORITY_MAX)
.setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC).setDefaults(Notification.DEFAULT_VIBRATE)
.addAction(android.R.drawable.ic_media_pause,"Stop sound",stopPending);
cancelOldAlertNotifications(this,3000);((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(notificationId,b.build());synchronized(ALERT_NOTIFICATIONS){ALERT_NOTIFICATIONS.put(notificationId,System.currentTimeMillis());}
playCustomSound();mainHandler.removeCallbacks(autoStop);mainHandler.postDelayed(autoStop,60000);
getSharedPreferences(PREF,0).edit().putString("last_alert",body+" @ "+new Date()).apply();
saveHistory(sym,price,target);
}
void playCustomSound(){stopAlarmSound();try{String u=getSharedPreferences(PREF,0).getString("sound_uri","");Uri uri=u.isEmpty()?RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM):Uri.parse(u);if(uri==null)uri=RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);alarmPlayer=new MediaPlayer();if(Build.VERSION.SDK_INT>=21)alarmPlayer.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());alarmPlayer.setDataSource(this,uri);alarmPlayer.setLooping(true);alarmPlayer.setVolume(1.0f,1.0f);alarmPlayer.prepare();alarmPlayer.start();}catch(Exception e){stopAlarmSound();try{alarmPlayer=new MediaPlayer();Uri u=RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);alarmPlayer.setDataSource(this,u);alarmPlayer.setLooping(true);alarmPlayer.setVolume(1.0f,1.0f);alarmPlayer.prepare();alarmPlayer.start();}catch(Exception ignored){stopAlarmSound();}}}
void stopAlarmSound(){mainHandler.removeCallbacks(autoStop);try{if(alarmPlayer!=null){if(alarmPlayer.isPlaying())alarmPlayer.stop();alarmPlayer.release();}}catch(Exception ignored){}alarmPlayer=null;}
void saveHistory(String sym,double price,double target){try{JSONArray h=new JSONArray(getSharedPreferences(PREF,0).getString("history","[]"));JSONObject o=new JSONObject();o.put("symbol",sym);o.put("price",price);o.put("target",target);o.put("time",new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(new Date()));h.put(o);while(h.length()>50){JSONArray n=new JSONArray();for(int i=1;i<h.length();i++)n.put(h.get(i));h=n;}getSharedPreferences(PREF,0).edit().putString("history",h.toString()).apply();FirebaseSync.syncNow();}catch(Exception ignored){}}
public void onDestroy(){if(executor!=null)executor.shutdownNow();super.onDestroy();}
}
