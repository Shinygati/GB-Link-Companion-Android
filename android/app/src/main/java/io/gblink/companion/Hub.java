package io.gblink.companion;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process-scoped link owner. USB loss never owns or stops the emulation thread. */
final class Hub {
    private static Hub instance;
    static synchronized Hub get(Context c){if(instance==null)instance=new Hub(c.getApplicationContext());return instance;}
    final Context context;final Store store;final UsbManager usb;
    final ExecutorService worker=Executors.newSingleThreadExecutor();
    final Handler main=new Handler(Looper.getMainLooper());
    final AtomicBoolean syncQueued=new AtomicBoolean();
    final AtomicBoolean keysQueued=new AtomicBoolean();
    final Set<String> blocked=ConcurrentHashMap.newKeySet();
    volatile UsbPort port;volatile Wire wire;volatile UsbDevice device;
    volatile boolean ready,busy;volatile int gbaKeys;
    volatile String message="Connect GB-Link over USB OTG",lastError="";
    volatile String installedFirmware="not checked";
    volatile boolean firmwareOffer,bootloaderOffer,waitingForBootloader;
    /** Set while a firmware offer came from Connect, so keeping the installed version goes on to start the helper. */
    private volatile boolean startAfterOffer;
    private String checkedDevice="",keptFirmware="";
    private UsbDevice permissionDevice;private Runnable permissionGranted;
    volatile Runnable listener;volatile String activeId;
    interface Job { void run()throws Exception; }
    interface Done { void finish(Exception error); }
    private Hub(Context context){
        this.context=context;usb=(UsbManager)context.getSystemService(Context.USB_SERVICE);
        try{store=new Store(new File(context.getFilesDir(),"library"));}catch(IOException e){throw new IllegalStateException(e);}
        IntentFilter filter=new IntentFilter();filter.addAction("io.gblink.companion.USB_PERMISSION");filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent intent){
            UsbDevice d=intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if("io.gblink.companion.USB_PERMISSION".equals(intent.getAction())){
                // An immutable PendingIntent carries no result extras, so ask UsbManager for the answer.
                UsbDevice asked=permissionDevice;Runnable next=permissionGranted;permissionDevice=null;permissionGranted=null;
                if(asked==null)return;
                if(usb.hasPermission(asked))next.run();
                else{message="USB permission denied. Tap Connect to retry.";changed();}
            }else if(UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())){
                if(d!=null&&device!=null&&d.getDeviceId()==device.getDeviceId())disconnect("GB-Link removed · keep playing; save write-back is pending");
            }else{
                if(d==null||!(Picoboot.matches(d)||isGbLink(d)))return;
                if(isGbLink(d)&&!busy)message="GB-Link attached · tap Connect to start the GBA helper";
                changed();main.postDelayed(()->{if(listener!=null)detect();},1000); // let the adapter finish starting
            }
        }};
        if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);else context.registerReceiver(receiver,filter);
    }
    void changed(){main.post(()->{Runnable r=listener;if(r!=null)r.run();});}
    List<UsbDevice> devices(){List<UsbDevice> out=new ArrayList<>();for(UsbDevice d:usb.getDeviceList().values())if(isGbLink(d))out.add(d);return out;}
    static boolean isGbLink(UsbDevice d){return Wire.isGbLink(d.getVendorId(),d.getProductId());}
    private void withPermission(UsbDevice d,Runnable next){
        if(usb.hasPermission(d)){next.run();return;}
        permissionDevice=d;permissionGranted=next;
        Intent i=new Intent("io.gblink.companion.USB_PERMISSION").setPackage(context.getPackageName());
        usb.requestPermission(d,PendingIntent.getBroadcast(context,0,i,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));
    }
    /** Looks at a newly attached adapter once: reads its firmware version, or offers to install to one in BOOTSEL. */
    void detect(){
        if(busy||port!=null||activeId!=null||permissionDevice!=null)return;
        List<UsbDevice> boot=bootloaders(),found=devices();
        if(boot.size()==1){
            if(checkedDevice.equals(boot.get(0).getDeviceName()))return;
            checkedDevice=boot.get(0).getDeviceName();waitingForBootloader=false;
            message="RP2040 BOOTSEL detected · ready to install bundled GB-Link firmware";bootloaderOffer=true;changed();return;
        }
        if(found.size()!=1||checkedDevice.equals(found.get(0).getDeviceName()))return;
        UsbDevice d=found.get(0);checkedDevice=d.getDeviceName();withPermission(d,()->checkFirmware(d));
    }
    private void checkFirmware(UsbDevice d){
        run("Checking GB-Link firmware",()->{
            UsbPort p=new UsbPort(usb,d);
            try{installedFirmware=readVersion(new Wire(p));}finally{p.close();}
            if(needsOffer(d)){startAfterOffer=false;firmwareOffer=true;message="Firmware "+installedFirmware+" · bundled "+FirmwareImage.VERSION;}
            else message="GB-Link firmware "+installedFirmware+" · tap Connect to start the GBA helper";
        },e->{if(e!=null)message="Could not check GB-Link firmware · "+e.getMessage();});
    }
    private static String readVersion(Wire w)throws IOException{String v=w.firmwareVersion();return v.equals("unknown")?w.firmwareVersion():v;}
    private boolean needsOffer(UsbDevice d){return FirmwareImage.compare(installedFirmware)!=0&&!keptFirmware.equals(d.getDeviceName()+" "+installedFirmware);}
    void connect(UsbDevice d){
        if(busy)return;
        checkedDevice=d.getDeviceName();
        if(!usb.hasPermission(d)){withPermission(d,()->connect(d));return;}
        run("Starting helper · switch on GBA holding START + SELECT",()->{
            disconnect("Connecting…");device=d;UsbPort p=new UsbPort(usb,d);port=p;Wire w=new Wire(p);wire=w;
            installedFirmware=readVersion(w);
            if(needsOffer(d)){
                startAfterOffer=true;firmwareOffer=true;message="Firmware "+installedFirmware+" · bundled "+FirmwareImage.VERSION;return;
            }
            startHelper(w,p);
        },error->{if(error!=null)disconnect("Connection failed · "+error.getMessage());});
    }
    private void startHelper(Wire w,UsbPort p)throws IOException{
            try(InputStream in=context.getAssets().open("gblink_companion_mb.gba")){w.start(bytes(in,262144),progress("Sending GBA helper"));}
            if(port!=p||p.closed)throw new IOException("GB-Link was removed");
            ready=true;message="GB-Link connected · GBA helper ready";
    }
    void continueWithInstalledFirmware(){
        firmwareOffer=false;
        UsbDevice now=device;if(now==null&&devices().size()==1)now=devices().get(0);
        if(now!=null)keptFirmware=now.getDeviceName()+" "+installedFirmware; // don't ask again until it is plugged in again
        if(!startAfterOffer){message="GB-Link firmware "+installedFirmware+" · tap Connect to start the GBA helper";changed();return;}
        run("Starting helper with installed firmware",()->{
            Wire w=wire;UsbPort p=port;if(w==null||p==null)throw new IOException("Reconnect GB-Link first");startHelper(w,p);
        },e->{if(e!=null)disconnect("Connection failed · "+e.getMessage());});
    }
    List<UsbDevice> bootloaders(){List<UsbDevice> list=new ArrayList<>();for(UsbDevice d:usb.getDeviceList().values())if(Picoboot.matches(d))list.add(d);return list;}
    void enterBootloader(Done done){
        if(activeId!=null){if(done!=null)done.finish(new IOException("Exit the game before updating adapter firmware"));return;}
        run("Rebooting GB-Link into BOOTSEL",()->{
            Wire w=wire;UsbPort opened=null;
            if(w==null){
                List<UsbDevice> found=devices();
                if(found.size()!=1||!usb.hasPermission(found.get(0)))throw new IOException("Connect GB-Link first, or hold BOOTSEL while plugging it in");
                opened=new UsbPort(usb,found.get(0));w=new Wire(opened);
            }
            waitingForBootloader=true;
            try{w.commandFrame(0x43);Wire.sleep(100);}finally{if(opened!=null)opened.close();}
            disconnect("Waiting for RP2040 BOOTSEL · keep the USB cable connected");
        },done);
    }
    void installFirmware(UsbDevice d){
        if(busy||activeId!=null)return;
        bootloaderOffer=false;waitingForBootloader=false;
        withPermission(d,()->flashFirmware(d));
    }
    private void flashFirmware(UsbDevice d){
        if(activeId!=null)return;
        run("Checking bundled RP2040 firmware",()->{
            FirmwareImage image;
            try(InputStream in=context.getAssets().open(FirmwareImage.FILE)){image=new FirmwareImage(bytes(in,1024*1024),FirmwareImage.SHA256);}
            File backups=new File(context.getFilesDir(),"firmware-backups");if(!backups.isDirectory()&&!backups.mkdirs())throw new IOException("Cannot create firmware backup folder");
            try(Picoboot boot=new Picoboot(usb,d)){
                image.install(boot,new File(backups,"rp2040-before-"+System.currentTimeMillis()+".gbfw"),progress("Installing / verifying GB-Link "+FirmwareImage.VERSION));
            }
            installedFirmware="awaiting reconnect verification";
            message="Firmware installed and verified · waiting for GB-Link to restart";
        },e->{if(e!=null){lastError=e.getMessage();message="Firmware update incomplete · "+e.getMessage();}changed();});
    }
    void disconnect(String why){ready=false;gbaKeys=0;UsbPort p=port;port=null;wire=null;device=null;if(p!=null)p.close();message=why;changed();}
    void run(String label,Job job,Done done){
        if(busy){if(done!=null)done.finish(new IOException("A cartridge operation is already running"));return;}
        busy=true;gbaKeys=0;message=label;changed();
        worker.execute(()->{
            Exception error=null;try{job.run();}catch(Exception e){error=e;lastError=e.getMessage();}
            busy=false;Exception result=error;main.post(()->{if(done!=null)done.finish(result);changed();});
        });
    }
    Wire require()throws IOException{Wire w=wire;if(!ready||w==null)throw new IOException("Reconnect GB-Link, start the GBA holding START + SELECT, and tap Connect.");return w;}
    Wire.Progress progress(String label){return (d,t)->{if(t>0)message=label+" · "+Math.min(100,(int)(100L*d/t))+"%";changed();};}
    void sync(String id,String force,Done done){
        run("Checking cartridge before save write-back",()->{
            Wire w=require();CartridgeSync.write(store,id,w,force,progress("Writing / verifying cartridge save"));
            blocked.remove(id);message=store.entry(id).pending()?"A newer save is pending":"Save verified on cartridge";
        },error->{if(error!=null){blocked.add(id);message="Save retained on phone · "+error.getMessage();}if(done!=null)done.finish(error);});
    }
    void autoSync(String id){
        if(!ready||busy||blocked.contains(id)||!syncQueued.compareAndSet(false,true))return;
        main.post(()->{
            try{
                if(!ready||busy||!store.entry(id).pending()){syncQueued.set(false);return;}
                sync(id,null,e->{syncQueued.set(false);});
            }catch(IOException e){syncQueued.set(false);lastError=e.getMessage();changed();}
        });
    }
    void pollKeys(){
        if(!context.getSharedPreferences("settings",0).getBoolean("gbaController",true)){gbaKeys=0;return;}
        if(!ready||busy||!keysQueued.compareAndSet(false,true))return;
        worker.execute(()->{try{if(busy||!ready)return;gbaKeys=require().keys();}catch(IOException e){gbaKeys=0;ready=false;message="GBA link unavailable · phone controls remain active";changed();}finally{keysQueued.set(false);}});
    }
    static byte[] bytes(InputStream in,int maximum)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
        while((n=in.read(b))!=-1){if(out.size()+n>maximum)throw new IOException("File is too large");out.write(b,0,n);}return out.toByteArray();
    }
}
