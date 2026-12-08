package dev.denver.dressroomadvanced;

import android.content.Context;
import android.graphics.Rect;
import android.os.*;
import android.util.Log;
import java.io.*;

/** SystemUI does not perform native subject detection. It submits a bounded read-only
 * FD to the worker and reads only verified mask packs. All calls are on the depth IO worker. */
final class VideoAutoClient {
    private static final String TAG="OneUIDepthMask";
    private int mode;
    private long modeAt, pollAt, hashAt;
    private String path, sha, packSha, status="";
    private long size, changed;
    private Rect crop;
    private VideoMaskPack pack, primedPack;
    private DepthEffects.PreparedVideo warmFirst;
    private Rect warmCrop;
    private DepthEffects.PreparedVideo prepared;
    private int id=-1;
    private final java.util.LinkedHashMap<Integer,DepthEffects.PreparedVideo> preparedCache=new java.util.LinkedHashMap<>(8,0.75f,true);
    private long cacheBytes;
    boolean hasPack(){return pack!=null;}
    private void log(String s){if(!s.equals(status)){status=s;Log.i(TAG,s);}}
    int mode(Context c) {
        long now=SystemClock.elapsedRealtime();
        if(now>=modeAt) {
            modeAt=now+1500;
            try {mode=VideoDepthBroker.readMode(c);}
            catch(Exception|LinkageError e){log("VIDEO_AUTO_PROVIDER_UNAVAILABLE "+e.getClass().getSimpleName());}
        }
        return mode;
    }
    void invalidateMode(){modeAt=0;}
    boolean isStatic(){return pack!=null&&pack.unique==1;}
    private void resetPack() {
        if(pack!=null)try{pack.close();}catch(IOException ignored){}
        pack=null;packSha=null;prepared=null;id=-1;crop=null;warmFirst=null;warmCrop=null;preparedCache.clear();cacheBytes=0;
    }
    /** Open only the ZIP index ahead of playback; never trust it until source SHA-256 matches. */
    void primeLocal(Context c) {
        if(primedPack!=null || pack!=null)return;
        File cached=new File(new File(c.getFilesDir(),"oneui-video-auto"),"active.zip");
        if(!cached.isFile()||cached.length()>VideoDepthBroker.MAX_PACK)return;
        try{primedPack=new VideoMaskPack(cached);log("VIDEO_AUTO_CACHE_PRIMED");}
        catch(IOException invalid){log("VIDEO_AUTO_LOCAL_CACHE_INVALID");}
    }
    private Rect ensureLocal(Context c,VideoPlaybackBridge.Sample sample,int dw,int dh)throws Exception {
        Rect mapped=VideoAutoGeometry.crop(sample.videoWidth(),sample.videoHeight(),dw,dh,sample.visibleSurface());
        if(mapped==null){log("VIDEO_AUTO_GEOMETRY_UNSUPPORTED");return null;}
        File file=new File(sample.sourcePath());long n=file.length(),m=file.lastModified(),now=SystemClock.elapsedRealtime();
        if(!sample.sourcePath().equals(path)||n!=size||m!=changed) {
            path=sample.sourcePath();size=n;changed=m;sha=null;hashAt=0;pollAt=0;resetPack();
        }
        if(sha==null&&now>=hashAt) {
            hashAt=now+5000;
            if(n<=0||n>VideoDepthBroker.LIMIT){log("VIDEO_AUTO_SOURCE_SIZE_UNSUPPORTED");return null;}
            try{
                String actual=VideoMaskPack.hash(file);
                if(file.length()!=n||file.lastModified()!=m)return null;
                sha=actual;
            }catch(Exception e){log("VIDEO_AUTO_SOURCE_UNREADABLE");return null;}
        }
        if(sha==null)return null;
        // Reopen the already copied SystemUI cache after process restart or a
        // source switch, only after validating the installed video's SHA-256.
        if(!sha.equals(packSha)&&pollAt==0) {
            primeLocal(c);
            if(primedPack!=null) {
                VideoMaskPack candidate=primedPack;primedPack=null;
                if(sha.equals(candidate.sha256)&&candidate.width==sample.videoWidth()&&candidate.height==sample.videoHeight()){
                    resetPack();pack=candidate;packSha=sha;log("VIDEO_AUTO_LOCAL_CACHE_HIT");
                }else candidate.close();
            }
        }
        return mapped;
    }
    /** Verified source/crop only. The first sampled mask is a provisional
     * startup approximation, not a confirmed playback position. No detection
     * or provider pack transfer is initiated by this path. */
    DepthEffects.PreparedVideo startup(Context c,VideoPlaybackBridge.Sample sample,int dw,int dh)throws Exception {
        if(mode(c)!=1)return null;
        Rect mapped=ensureLocal(c,sample,dw,dh);
        if(mapped==null||pack==null||!sha.equals(packSha)
                ||pack.width!=sample.videoWidth()||pack.height!=sample.videoHeight())return null;
        if(warmFirst!=null&&mapped.equals(warmCrop))return warmFirst;
        // Hold one additional prepared mask, bounded independently of the LRU.
        // Do not change the active temporal mask or its id.
        DepthEffects.PreparedVideo first=preparedCache.get(pack.firstMask());
        if(!mapped.equals(crop))first=null;
        if(first==null)first=DepthEffects.prepareVideo(pack.png(pack.firstMask()),mapped);
        if(first!=null&&first.mask().getAllocationByteCount()<=4L*1024*1024){
            warmFirst=first;warmCrop=new Rect(mapped);
        }
        if(first!=null)log("VIDEO_AUTO_FIRST_MASK_PREPARED");
        return first;
    }
    DepthEffects.PreparedVideo select(Context c,VideoPlaybackBridge.Sample sample,int dw,int dh)throws Exception {
        if(!sample.hasPosition())return null;
        Rect mapped=ensureLocal(c,sample,dw,dh);
        if(mapped==null)return null;
        long now=SystemClock.elapsedRealtime();
        if(!sha.equals(packSha)&&now>=pollAt) {
            pollAt=now+2000;
            Bundle args=new Bundle();args.putInt("width",sample.videoWidth());args.putInt("height",sample.videoHeight());
            Bundle reply=c.getContentResolver().call(VideoDepthBroker.URI,"lookup",sha,args);
            if(reply==null){log("VIDEO_AUTO_NO_RESPONSE");return null;}
            String result=reply.getString("status","");
            if("missing".equals(result)){
                try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(new File(sample.sourcePath()),ParcelFileDescriptor.MODE_READ_ONLY)){
                    args.putParcelable("media",fd);
                    reply=c.getContentResolver().call(VideoDepthBroker.URI,"submit",sha,args);
                    result=reply==null?"no_response":reply.getString("status","");
                }
            }
            log("VIDEO_AUTO_"+result.toUpperCase(java.util.Locale.ROOT));
            if("ready".equals(result)&&reply!=null) {
                ParcelFileDescriptor descriptor=reply.getParcelable("pack",ParcelFileDescriptor.class);
                if(descriptor==null)return null;
                File dir=new File(c.getFilesDir(),"oneui-video-auto");
                if(!dir.isDirectory()&&!dir.mkdirs()){descriptor.close();return null;}
                File temp=File.createTempFile("pack-",".tmp",dir);
                try {
                    try(InputStream in=new ParcelFileDescriptor.AutoCloseInputStream(descriptor);OutputStream out=new FileOutputStream(temp)){
                        byte[] b=new byte[65536];int k;long length=0;
                        while((k=in.read(b))!=-1){length+=k;if(length>VideoDepthBroker.MAX_PACK)throw new IOException("Cache too large");out.write(b,0,k);}
                    }
                    try(VideoMaskPack verify=new VideoMaskPack(temp)){
                        if(!sha.equals(verify.sha256)||verify.width!=sample.videoWidth()||verify.height!=sample.videoHeight())throw new IOException("Wrong cached source");
                    }
                    resetPack();
                    File destination=new File(dir,"active.zip");
                    if(!temp.renameTo(destination))throw new IOException("Cache rename failed");
                    pack=new VideoMaskPack(destination);packSha=sha;
                }finally{temp.delete();}
            }
        }
        if(pack==null||!sha.equals(packSha))return null;
        int next=pack.maskNearestAt(sample.positionMs());
        if(next<0)return null;
        DepthEffects.PreparedVideo result=prepare(next,mapped);
        if(SystemClock.elapsedRealtime()-sample.sampledAtMs()>500)return null;
        return result;
    }
    private DepthEffects.PreparedVideo prepare(int next,Rect mapped)throws Exception {
        if(!mapped.equals(crop)){
            preparedCache.clear();cacheBytes=0;id=-1;prepared=null;crop=new Rect(mapped);
        }
        if(next!=id){
            if(preparedCache.containsKey(next))prepared=preparedCache.get(next);
            else{
                prepared=next==pack.firstMask()&&warmFirst!=null&&mapped.equals(warmCrop)
                        ?warmFirst:DepthEffects.prepareVideo(pack.png(next),mapped);
                long bytes=prepared==null?0:prepared.mask().getAllocationByteCount();
                if(bytes<=12L*1024*1024){
                    while(!preparedCache.isEmpty()&&(preparedCache.size()>=4||cacheBytes+bytes>12L*1024*1024)){
                        var it=preparedCache.entrySet().iterator();var oldest=it.next();
                        // Preserve the first sampled mask when possible: Samsung often
                        // starts the video again near the beginning on wake.
                        if(oldest.getKey()==pack.firstMask()&&it.hasNext())oldest=it.next();
                        if(oldest.getValue()!=null)cacheBytes-=oldest.getValue().mask().getAllocationByteCount();
                        it.remove();
                    }
                    preparedCache.put(next,prepared);cacheBytes+=bytes;
                }
            }
            id=next;
        }
        return prepared;
    }
}
