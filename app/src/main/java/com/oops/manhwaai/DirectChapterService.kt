package com.oops.manhwaai

import android.app.*
import android.content.*
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import android.util.Base64
import android.webkit.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

class DirectChapterService : Service() {
    companion object {
        private const val CHANNEL = "oops_direct_extract"
        private const val NOTIFY = 71
        @Volatile var status = JSONObject().put("state","idle").toString()
        fun library(c: Context) = File(c.filesDir,"direct-library").apply { mkdirs() }
        fun idFor(url: String): String = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        fun saved(c: Context): JSONArray {
            val out=JSONArray()
            library(c).listFiles()?.sortedBy { it.name }?.forEach { dir ->
                val manifest=File(dir,"chapter.json")
                if(dir.isDirectory && !dir.name.endsWith(".tmp") && manifest.isFile) runCatching { out.put(JSONObject(manifest.readText()).put("id",dir.name)) }
            }
            return out
        }
    }
    private val main=Handler(Looper.getMainLooper())
    private var web: WebView?=null
    private var worker: Thread?=null
    @Volatile private var cancelled=false
    private var busy=false
    private var address=""
    private var generation=0
    private val watchdog=Runnable { finish("failed","Page timed out") }
    override fun onBind(i:Intent?):IBinder?=null
    override fun onCreate(){super.onCreate();getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL,"Chapter extraction",NotificationManager.IMPORTANCE_LOW))}
    override fun onStartCommand(i:Intent?,flags:Int,startId:Int):Int {
        if(i?.action=="cancel"){cancelled=true;worker?.interrupt();if(worker==null)finish("cancelled",null);return START_NOT_STICKY}
        if(busy)return START_NOT_STICKY
        val u=i?.getStringExtra("url").orEmpty()
        val parsed=runCatching { Uri.parse(u) }.getOrNull()
        if(parsed?.scheme !in listOf("http","https") || parsed?.host.isNullOrBlank()){stopSelf();return START_NOT_STICKY}
        address=u;busy=true;cancelled=false;generation++
        startForeground(NOTIFY,note(-1,"Reading page"))
        report("collecting",-1,"Reading page")
        load(generation)
        return START_NOT_STICKY
    }
    private fun report(state:String,pct:Int,msg:String){status=JSONObject().put("state",state).put("percent",pct).put("message",msg).put("url",address).put("id",idFor(address)).toString()}
    private fun note(pct:Int,msg:String):Notification {
        val cancel=PendingIntent.getService(this,0,Intent(this,DirectChapterService::class.java).setAction("cancel"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open=PendingIntent.getActivity(this,1,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("oops! · Extracting chapter").setContentText(msg).setProgress(100,pct.coerceAtLeast(0),pct<0).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,"Cancel",cancel).build()).build()
    }
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun load(token:Int){
        val w=WebView(applicationContext);web=w
        w.settings.javaScriptEnabled=true;w.settings.domStorageEnabled=true;w.settings.loadsImagesAutomatically=true
        w.measure(1080,1920);w.layout(0,0,1080,1920)
        w.addJavascriptInterface(object{
            @JavascriptInterface fun onResult(raw:String){main.post { if(token==generation&&busy) collected(raw) }}
        },"SirmaDirect")
        var injected=false
        w.webViewClient=object:WebViewClient(){
            override fun onPageFinished(view:WebView,url:String){if(injected||token!=generation)return;injected=true
                view.evaluateJavascript(assets.open("direct-extractor.js").bufferedReader().use{it.readText()},null)
            }
        }
        main.postDelayed(watchdog,180000)
        w.loadUrl(address)
    }
    private fun collected(raw:String){
        if(worker!=null)return
        main.removeCallbacks(watchdog)
        val obj=runCatching { JSONObject(raw) }.getOrElse { finish("failed","Invalid reader response");return }
        if(obj.has("error")){finish("failed",obj.optString("error"));return}
        val a=obj.optJSONArray("images")?:JSONArray()
        if(a.length()==0||a.length()>250){finish("failed","Invalid image count: "+a.length());return}
        val urls=List(a.length()){a.getString(it)}
        val w=web?:return
        val agent=w.settings.userAgentString
        val pageHost=Uri.parse(address).host
        val cookies=CookieManager.getInstance().getCookie(address)
        w.removeJavascriptInterface("SirmaDirect");w.destroy();web=null
        worker=thread(name="oops-direct-download"){
            try{
                val id=idFor(address);val tmp=File(library(this),id+".tmp").apply{mkdirs()}
                val names=mutableListOf<String>()
                for((index,url) in urls.withIndex()){
                    if(cancelled||Thread.currentThread().isInterrupted)throw InterruptedException()
                    val base="page_%04d".format(index+1)
                    val existing=tmp.listFiles()?.firstOrNull { it.name.startsWith(base+".") && valid(it) }
                    val f=existing?:download(url,tmp,base,agent,if(Uri.parse(url).host==pageHost)cookies else null)
                    names.add(f.name)
                    val pct=(index+1)*100/urls.size
                    report("downloading",pct,"Downloading "+(index+1)+"/"+urls.size)
                    getSystemService(NotificationManager::class.java).notify(NOTIFY,note(pct,"Downloading "+(index+1)+"/"+urls.size))
                }
                val meta=JSONObject().put("title",obj.optString("title","Chapter")).put("url",address).put("pages",JSONArray(names))
                File(tmp,"chapter.json").writeText(meta.toString())
                val dest=File(library(this),id)
                check(!dest.exists() || dest.deleteRecursively()) { "Could not replace previous chapter" }
                check(tmp.renameTo(dest)) { "Could not save chapter" }
                main.post { finish("saved","Saved "+names.size+" pages",100) }
            }catch(e:Exception){main.post { finish(if(cancelled||e is InterruptedException)"cancelled" else "failed",e.message) }}
        }
    }
    private fun valid(f:File):Boolean{
        if(f.length()<=0)return false
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(f.path,bounds)
        if(bounds.outWidth<80||bounds.outHeight<80)return false
        val sample=BitmapFactory.Options().apply{inSampleSize=16}
        val bitmap=BitmapFactory.decodeFile(f.path,sample)?:return false
        bitmap.recycle();return true
    }
    private fun download(u:String,dir:File,base:String,agent:String,cookies:String?):File{
        var last:Exception?=null
        repeat(3){
            if(cancelled||Thread.currentThread().isInterrupted)throw InterruptedException()
            var c:HttpURLConnection?=null;val part=File(dir,base+".part")
            try{
                c=URL(u).openConnection() as HttpURLConnection;c.connectTimeout=15000;c.readTimeout=30000
                c.setRequestProperty("User-Agent",agent);c.setRequestProperty("Referer",address)
                if(!cookies.isNullOrBlank())c.setRequestProperty("Cookie",cookies)
                c.instanceFollowRedirects=true
                check(c.responseCode in 200..299){"HTTP "+c.responseCode}
                val type=c.contentType.orEmpty().substringBefore(';').lowercase()
                val ext=when(type){"image/png"->"png";"image/webp"->"webp";"image/gif"->"gif";"image/avif"->"avif";"image/jpeg"->"jpg";else->throw IllegalStateException("Not an image: "+type)}
                c.inputStream.use { input->part.outputStream().use { out->
                    val buf=ByteArray(32768);var total=0L
                    while(true){if(cancelled||Thread.currentThread().isInterrupted)throw InterruptedException();val n=input.read(buf);if(n<0)break;total+=n;check(total<=50L*1024*1024){"Image too large"};out.write(buf,0,n)}
                }}
                if(c.contentLengthLong>=0)check(part.length()==c.contentLengthLong){"Truncated image"}
                check(valid(part)){"Invalid image"}
                val target=File(dir,base+"."+ext);check(part.renameTo(target)){"Could not save image"};return target
            }catch(e:Exception){last=e;part.delete();if(e is InterruptedException)throw e}finally{c?.disconnect()}
            Thread.sleep(500)
        }
        throw last?:IllegalStateException("Download failed")
    }
    private fun finish(state:String,msg:String?,pct:Int=-1){
        main.removeCallbacks(watchdog);generation++;web?.removeJavascriptInterface("SirmaDirect");web?.destroy();web=null;worker=null;busy=false
        report(state,pct,msg.orEmpty());stopForeground(STOP_FOREGROUND_REMOVE);stopSelf()
    }
    override fun onDestroy(){cancelled=true;worker?.interrupt();main.removeCallbacks(watchdog);web?.destroy();web=null;super.onDestroy()}
}

class DirectChapterBridge(private val c:Context){
    private var cachedKey="";private var cached=""
    @JavascriptInterface fun start(url:String){androidx.core.content.ContextCompat.startForegroundService(c,Intent(c,DirectChapterService::class.java).putExtra("url",url))}
    @JavascriptInterface fun cancel(){c.startService(Intent(c,DirectChapterService::class.java).setAction("cancel"))}
    @JavascriptInterface fun status()=DirectChapterService.status
    @JavascriptInterface fun chapters()=DirectChapterService.saved(c).toString()
    @Synchronized private fun data(id:String,index:Int):String{
        require(id.matches(Regex("[0-9a-f]{32}")));val dir=File(DirectChapterService.library(c),id)
        val m=JSONObject(File(dir,"chapter.json").readText());val name=m.getJSONArray("pages").getString(index)
        require(name.matches(Regex("page_[0-9]{4}\\.(jpg|png|webp|gif|avif)")))
        val key=id+":"+index;if(key!=cachedKey){cached=Base64.encodeToString(File(dir,name).readBytes(),Base64.NO_WRAP);cachedKey=key};return cached
    }
    @JavascriptInterface fun pageLength(id:String,index:Int)=data(id,index).length
    @JavascriptInterface fun pageChunk(id:String,index:Int,offset:Int):String{val d=data(id,index);if(offset<0||offset>=d.length)return "";return d.substring(offset,minOf(d.length,offset+49152))}
}