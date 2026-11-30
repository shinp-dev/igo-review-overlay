package com.shinpstudio.igoreview;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Foreground screen capture service with a pass-through drawing window and
 * separate touch controls.
 */
public final class ReviewOverlayService extends Service {
    static final String EXTRA_CAPTURE="capture_data";
    private static final String ACTION_STOP="com.shinpstudio.igoreview.STOP";
    private static final String CHANNEL="igo_review";
    private static final String TAG="IgoReview";
    private static final int TICK_MS=400;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService engine=Executors.newSingleThreadExecutor();
    private final List<View> windows=new ArrayList<>();
    private final Rect frame=new Rect();
    // Publish a new snapshot after calibration. Null pauses recognition.
    private volatile Rect captureFrame;
    private AppSettings settings;
    private GoAnalysisEngine analysisEngine;
    private Context overlayContext;
    private WindowManager manager;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private int screenWidth,screenHeight,boardSize;
    private TextView toggleZone;
    private View upperHandle,lowerHandle;
    private WindowManager.LayoutParams toggleParams;
    private TextView status,turnButton;
    private BoardDraw drawing;
    private BoardRecognizer.Position pending,stable,evaluated;
    private KataGoClient.Result result;
    private int confirmations,misses,turnOverride=BoardRecognizer.UNKNOWN;
    private int generation;
    private Future<?> task;
    private boolean adjusting,shown;
    private int[] problem;
    private View problemPicker;
    private Button problemButton;
    private long lastSample;
    private final MediaProjection.Callback projectionCallback=new MediaProjection.Callback(){
        @Override public void onStop(){ui.post(ReviewOverlayService.this::stopSelf);}
        @Override public void onCapturedContentResize(int width,int height){
            if(width!=screenWidth||height!=screenHeight){
                Log.w(TAG,"Captured content resized to "+width+"x"+height
                    +" (expected "+screenWidth+"x"+screenHeight+")");
                ui.post(()->{message("画面サイズが変わりました。解析を再開始してください");stopSelf();});
            }
        }
    };

    @Override public IBinder onBind(Intent i){return null;}

    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent==null||ACTION_STOP.equals(intent.getAction())){stopSelf();return START_NOT_STICKY;}
        if(projection!=null)return START_NOT_STICKY;
        Intent consent=intent.getParcelableExtra(EXTRA_CAPTURE,Intent.class);
        if(consent==null){stopSelf();return START_NOT_STICKY;}
        try{
            settings=new AppSettings(this);
            boardSize=settings.boardSize();
            analysisEngine=new NativeGoAnalysisEngine(this,settings);
            startForeground(1,notification());
            startCapture(consent);
            buildWindows();
            captureFrame=new Rect(frame);
        }catch(Exception error){
            Log.e(TAG,"Cannot start review overlay",error);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification(){
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"囲碁盤面解析",NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop=PendingIntent.getService(this,0,new Intent(this,ReviewOverlayService.class)
            .setAction(ACTION_STOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL)
            .setContentTitle("囲碁"+boardSize+"路 解析オーバーレイ")
            .setContentText("画面共有中。終了は通知から操作できます")
            .setSmallIcon(android.R.drawable.ic_menu_search).setOngoing(true)
            .addAction(new Notification.Action.Builder(null,"終了",stop).build()).build();
    }

    private void startCapture(Intent consent){
        Display display=getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        overlayContext=createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,null);
        manager=overlayContext.getSystemService(WindowManager.class);
        Rect bounds=manager.getMaximumWindowMetrics().getBounds();
        screenWidth=bounds.width();screenHeight=bounds.height();
        frame.set(settings.grid(screenWidth,screenHeight));
        captureThread=new HandlerThread("igo-review-capture");
        captureThread.start();captureHandler=new Handler(captureThread.getLooper());
        reader=ImageReader.newInstance(screenWidth,screenHeight,PixelFormat.RGBA_8888,3);
        projection=getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK,consent);
        if(projection==null)throw new IllegalStateException("画面共有を開始できません");
        projection.registerCallback(projectionCallback,ui);
        virtualDisplay=projection.createVirtualDisplay("IgoReview",screenWidth,screenHeight,
            overlayContext.getResources().getConfiguration().densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader.getSurface(),null,captureHandler);
        if(virtualDisplay==null)throw new IllegalStateException("仮想画面を作成できません");
        reader.setOnImageAvailableListener(this::readFrame,captureHandler);
        Log.i(TAG,"Screen capture started: "+screenWidth+"x"+screenHeight+", frame="+frame.toShortString());
    }

    private static final int POSITION_SLOTS=5;

    private void buildWindows(){
        shown=settings.show();
        drawing=new BoardDraw(overlayContext);
        WindowManager.LayoutParams canvasParams=params(-1,-1,"IgoAnalysisDisplay");
        canvasParams.flags|=WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        // Android untrusted touch overlay limit: keep this window below 0.8.
        canvasParams.alpha=.74f;
        add(drawing,canvasParams);
        addHandle(true);
        addHandle(false);

        // A visible green toggle ABOVE the topmost stones. Never place it beside the
        // rightmost intersections: MediaProjection would read the toggle as board pixels.
        toggleZone=new TextView(overlayContext);
        toggleZone.setGravity(Gravity.CENTER);
        toggleZone.setTextColor(Color.WHITE);
        toggleZone.setTypeface(Typeface.DEFAULT_BOLD);
        toggleZone.setTextSize(11);
        toggleZone.setPadding(dp(6),0,dp(6),0);
        toggleZone.setOnClickListener(v->{
            shown=!shown;settings.show(shown);
            updateToggle();drawing.invalidate();
            if(shown&&stable!=null&&(result==null||!stable.same(evaluated)))analyze(stable);
            if(!shown&&stable!=null&&stable.turn!=BoardRecognizer.UNKNOWN)showRecognizedTurn(stable.turn);
        });
        toggleParams=params(dp(126),dp(23),"IgoAboveBoardToggle");
        positionToggle();
        add(toggleZone,toggleParams);

        LinearLayout panel=new LinearLayout(overlayContext);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(8),dp(5),dp(8),dp(5));
        panel.setBackground(round(0xee233749,dp(10)));
        status=new TextView(overlayContext);
        status.setText(boardSize+"路の盤面を読み取り中…");status.setTextColor(Color.WHITE);
        status.setTextSize(12);status.setGravity(Gravity.CENTER);
        LinearLayout header=new LinearLayout(overlayContext);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(status,new LinearLayout.LayoutParams(0,-2,1f));
        Button positions=new Button(overlayContext);
        positions.setAllCaps(false);positions.setText("盤面位置");positions.setTextSize(11);
        positions.setMinWidth(0);positions.setMinimumWidth(0);
        positions.setOnClickListener(v->showPositionMenu(v));
        header.addView(positions,new LinearLayout.LayoutParams(-2,-2));
        problemButton=new Button(overlayContext);
        problemButton.setAllCaps(false);problemButton.setText("詰碁");problemButton.setTextSize(11);
        problemButton.setMinWidth(0);problemButton.setMinimumWidth(0);
        problemButton.setOnClickListener(v->showProblemMenu(v));
        header.addView(problemButton,new LinearLayout.LayoutParams(-2,-2));
        panel.addView(header,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout row=new LinearLayout(overlayContext);
        row.setGravity(Gravity.CENTER);
        panel.addView(row);
        Button side=new Button(overlayContext);
        turnButton=side;
        side.setAllCaps(false);side.setText("手番: 自動");side.setTextSize(11);
        side.setOnClickListener(v->{
            turnOverride=turnOverride==BoardRecognizer.UNKNOWN?BoardRecognizer.BLACK:
                turnOverride==BoardRecognizer.BLACK?BoardRecognizer.WHITE:BoardRecognizer.UNKNOWN;
            side.setText(turnOverride==BoardRecognizer.UNKNOWN?"手番: 自動":
                turnOverride==BoardRecognizer.BLACK?"手番: 黒":"手番: 白");
            if(stable!=null){
                int turn=turnOverride==BoardRecognizer.UNKNOWN?stable.turn:turnOverride;
                if(turn!=BoardRecognizer.UNKNOWN)analyze(new BoardRecognizer.Position(stable.stones,stable.last,turn));
            }
        });
        row.addView(side,buttonWidth());
        Button refresh=new Button(overlayContext);
        refresh.setAllCaps(false);refresh.setText("解析");refresh.setTextSize(12);
        refresh.setOnClickListener(v->{
            if(stable!=null){
                int turn=turnOverride==BoardRecognizer.UNKNOWN?stable.turn:turnOverride;
                if(turn!=BoardRecognizer.UNKNOWN)analyze(new BoardRecognizer.Position(stable.stones,stable.last,turn));
                else message("最終着手が読み取れません。手番を選択してください");
            }
        });
        row.addView(refresh,buttonWidth());
        Button adjust=new Button(overlayContext);
        adjust.setAllCaps(false);adjust.setText("枠調整");adjust.setTextSize(11);
        adjust.setOnClickListener(v->{
            if(problemPicker!=null)finishProblemPicker();
            clearProblem();
            adjusting=!adjusting;
            captureFrame=null;
            upperHandle.setVisibility(adjusting?View.VISIBLE:View.GONE);
            lowerHandle.setVisibility(adjusting?View.VISIBLE:View.GONE);
            adjust.setText(adjusting?"調整完了":"枠調整");
            misses=0;
            clearPosition();
            if(adjusting)message("左右のハンドルを外周交点に合わせてください");
            else{
                settings.saveGrid(frame,screenWidth,screenHeight);
                message("盤面枠を保存しました。認識を再開します");
                captureFrame=new Rect(frame);
                Log.i(TAG,"Board calibrated: "+frame.toShortString());
            }
        });
        row.addView(adjust,buttonWidth());
        Button stop=new Button(overlayContext);
        stop.setAllCaps(false);stop.setText("終了");stop.setTextSize(12);
        stop.setOnClickListener(v->stopSelf());
        row.addView(stop,buttonWidth());
        WindowManager.LayoutParams panelParams=params(
            Math.min(dp(360),screenWidth-dp(12)),-2,"IgoReviewControls");
        panelParams.gravity=Gravity.TOP|Gravity.CENTER_HORIZONTAL;
        panelParams.y=Math.min(Math.round(screenHeight*.83f),screenHeight-dp(95));
        add(panel,panelParams);
    }


    // Named local slots are independent of the last-used frame.
    private android.content.SharedPreferences positionPreferences() {
        return getSharedPreferences("board-position-presets", MODE_PRIVATE);
    }

    private String positionKey(int slot) {
        return "go_" + boardSize + "_" + slot;
    }

    private boolean validPosition(Rect r) {
        if (r.left < 0 || r.top < 0 || r.right > screenWidth || r.bottom > screenHeight
                || r.width() < dp(240) || r.height() < dp(240)) return false;
        return true;
    }

    private Rect readPosition(int slot) {
        String value = positionPreferences().getString(positionKey(slot), "");
        String[] parts = value.split(",");
        if (parts.length != 4) return null;
        try {
            float[] coords = new float[4];
            for (int i = 0; i < 4; i++) {
                coords[i] = Float.parseFloat(parts[i]);
                if (!Float.isFinite(coords[i]) || coords[i] < 0 || coords[i] > 1) return null;
            }
            Rect r = new Rect(Math.round(coords[0] * screenWidth), Math.round(coords[1] * screenHeight),
                    Math.round(coords[2] * screenWidth), Math.round(coords[3] * screenHeight));
            return validPosition(r) ? r : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void writePosition(int slot, Rect r) {
        String value = (r.left / (float) screenWidth) + "," + (r.top / (float) screenHeight)
                + "," + (r.right / (float) screenWidth) + "," + (r.bottom / (float) screenHeight);
        positionPreferences().edit().putString(positionKey(slot), value).apply();
    }

    private void clearProblem(){
        problem=null;
        generation++;
        if(task!=null)task.cancel(!settings.preferGpu());
        result=null;evaluated=null;
        if(problemButton!=null)problemButton.setText("詰碁");
        if(drawing!=null)drawing.invalidate();
    }

    private void showProblemMenu(View anchor){
        if(adjusting)return;
        if(problemPicker!=null){finishProblemPicker();message("範囲指定を中止しました");return;}
        PopupMenu menu=new PopupMenu(overlayContext,anchor);
        menu.getMenu().add(0,1,0,"詰碁の範囲と対象石を指定");
        menu.getMenu().add(0,2,1,"通常解析に戻る");
        menu.setOnMenuItemClickListener(item->{
            if(item.getItemId()==1)startProblemPicker();
            else {clearProblem();message("通常解析に戻りました");}
            return true;
        });
        menu.show();
    }

    private void startProblemPicker(){
        if(stable==null){message("先に盤面を認識してください");return;}
        if(problemPicker!=null)return;
        final BoardRecognizer.Position snapshot=stable;
        generation++;
        if(task!=null)task.cancel(!settings.preferGpu());
        result=null;evaluated=null;drawing.invalidate();
        captureFrame=null; // Do not recognize selection graphics as stones.
        message("範囲をドラッグ → 対象石をタップ");
        final float dx=frame.width()/(float)(boardSize-1),dy=frame.height()/(float)(boardSize-1);
        final int left=Math.max(0,frame.left-Math.round(dx/2)),top=Math.max(0,frame.top-Math.round(dy/2));
        final int right=Math.min(screenWidth,frame.right+Math.round(dx/2)),bottom=Math.min(screenHeight,frame.bottom+Math.round(dy/2));
        View picker=new View(overlayContext){
            final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
            int x1=-1,y1=-1,x2=-1,y2=-1;
            boolean selected=false;
            int col(float x){return clamp(Math.round((x+left-frame.left)/dx),0,boardSize-1);}
            int row(float y){return clamp(Math.round((y+top-frame.top)/dy),0,boardSize-1);}
            @Override public boolean onTouchEvent(MotionEvent event){
                int x=col(event.getX()),y=row(event.getY());
                if(event.getActionMasked()==MotionEvent.ACTION_CANCEL){finishProblemPicker();return true;}
                if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
                    if(!selected){x1=x2=x;y1=y2=y;invalidate();}
                    return true;
                }
                if(event.getActionMasked()==MotionEvent.ACTION_MOVE&&!selected){
                    x2=x;y2=y;invalidate();return true;
                }
                if(event.getActionMasked()==MotionEvent.ACTION_UP){
                    if(!selected){
                        x2=x;y2=y;
                        if(x1==x2&&y1==y2){message("対象範囲をドラッグしてください");return true;}
                        selected=true;invalidate();message("生死を調べる対象石をタップ");return true;
                    }
                    int l=Math.min(x1,x2),t=Math.min(y1,y2),r=Math.max(x1,x2),b=Math.max(y1,y2);
                    if(x<l||x>r||y<t||y>b||snapshot.stones[y*boardSize+x]==BoardRecognizer.EMPTY){
                        message("指定範囲内の黒石か白石を選んでください");return true;
                    }
                    problem=new int[]{l,t,r,b,y*boardSize+x};
                    problemButton.setText("詰碁 ON");
                    finishProblemPicker();
                    message("手番を選び、解析を押してください");
                    return true;
                }
                return true;
            }
            @Override protected void onDraw(Canvas canvas){
                super.onDraw(canvas);
                if(x1<0)return;
                pen.setColor(0xfff7b94a);pen.setStyle(Paint.Style.STROKE);pen.setStrokeWidth(dp(2));
                canvas.drawRect(frame.left-left+(Math.min(x1,x2)-.44f)*dx,
                    frame.top-top+(Math.min(y1,y2)-.44f)*dy,
                    frame.left-left+(Math.max(x1,x2)+.44f)*dx,
                    frame.top-top+(Math.max(y1,y2)+.44f)*dy,pen);
            }
        };
        problemPicker=picker;
        WindowManager.LayoutParams pp=params(right-left,bottom-top,"IgoProblemPicker");
        pp.x=left;pp.y=top;
        add(picker,pp);
        picker.setOnLongClickListener(v->{finishProblemPicker();return true;});
    }

    private void finishProblemPicker(){
        if(problemPicker!=null){
            manager.removeView(problemPicker);windows.remove(problemPicker);problemPicker=null;
        }
        pending=null;confirmations=0;
        if(!adjusting)captureFrame=new Rect(frame);
        drawing.invalidate();
    }

    private void showPositionMenu(View anchor) {
        PopupMenu popup = new PopupMenu(overlayContext, anchor);
        android.view.SubMenu saves = popup.getMenu().addSubMenu("現在の枠を保存");
        for (int i = 1; i <= POSITION_SLOTS; i++) {
            boolean exists = readPosition(i) != null;
            popup.getMenu().add(0, i, i, "位置 " + i + (exists ? " を呼び出す" : "（未保存）"))
                    .setEnabled(exists);
            boolean occupied = positionPreferences().contains(positionKey(i));
            saves.add(0, 100 + i, i, "位置 " + i + (occupied ? " に上書き保存" : " に保存"));
        }
        popup.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id >= 101 && id <= 100 + POSITION_SLOTS) {
                if (!validPosition(frame)) {
                    Toast.makeText(this, "盤面枠を調整してから保存してください", Toast.LENGTH_SHORT).show();
                    return true;
                }
                int slot = id - 100;
                writePosition(slot, frame);
                settings.saveGrid(frame,screenWidth,screenHeight);
                Toast.makeText(this, "位置 " + slot + " を保存しました", Toast.LENGTH_SHORT).show();
                return true;
            }
            if (id >= 1 && id <= POSITION_SLOTS) {
                Rect r = readPosition(id);
                if (r == null) return true;
                applyPosition(r);
                Toast.makeText(this, "位置 " + id + " を呼び出しました", Toast.LENGTH_SHORT).show();
                return true;
            }
            return false;
        });
        popup.show();
    }

    private void applyPosition(Rect r) {
        if(problemPicker!=null)finishProblemPicker();
        clearProblem();
        captureFrame=null;
        frame.set(r);
        WindowManager.LayoutParams upper=(WindowManager.LayoutParams)upperHandle.getLayoutParams();
        WindowManager.LayoutParams lower=(WindowManager.LayoutParams)lowerHandle.getLayoutParams();
        moveHandle(upper,true);manager.updateViewLayout(upperHandle,upper);
        moveHandle(lower,false);manager.updateViewLayout(lowerHandle,lower);
        positionToggle();
        clearPosition();
        misses=0;
        settings.saveGrid(frame,screenWidth,screenHeight);
        message(adjusting?"調整完了を押すと認識を再開します":"盤面を読み取り中…");
        if(!adjusting)captureFrame=new Rect(frame);
    }

    private LinearLayout.LayoutParams buttonWidth(){
        return new LinearLayout.LayoutParams(0,-2,1f);
    }
    private WindowManager.LayoutParams params(int w,int h,String title){
        WindowManager.LayoutParams p=new WindowManager.LayoutParams(w,h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT);
        p.gravity=Gravity.TOP|Gravity.LEFT;
        p.setFitInsetsTypes(0);
        p.layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        p.setTitle(title);
        return p;
    }
    private void add(View view,WindowManager.LayoutParams p){
        manager.addView(view,p);windows.add(view);
    }
    private void addHandle(boolean upper){
        TextView knob=new TextView(overlayContext);
        knob.setText(upper?"↖":"↘");knob.setTextSize(17);
        knob.setTextColor(Color.WHITE);knob.setGravity(Gravity.CENTER);
        knob.setBackground(round(0xff137365,dp(9)));
        knob.setVisibility(View.GONE);
        if(upper)upperHandle=knob;else lowerHandle=knob;
        knob.setContentDescription(upper?"左上交点を移動":"右下交点を移動");
        WindowManager.LayoutParams p=params(dp(30),dp(30),upper?"IgoTopLeft":"IgoBottomRight");
        moveHandle(p,upper);
        knob.setOnTouchListener(new View.OnTouchListener(){
            float downX,downY;int oldX,oldY;
            @Override public boolean onTouch(View v,MotionEvent event){
                switch(event.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:
                        downX=event.getRawX();downY=event.getRawY();
                        oldX=upper?frame.left:frame.right;oldY=upper?frame.top:frame.bottom;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int x=oldX+Math.round(event.getRawX()-downX);
                        int y=oldY+Math.round(event.getRawY()-downY);
                        if(upper){
                            frame.left=clamp(x,0,frame.right-dp(240));
                            frame.top=clamp(y,0,frame.bottom-dp(240));
                        }else{
                            frame.right=clamp(x,frame.left+dp(240),screenWidth-1);
                            frame.bottom=clamp(y,frame.top+dp(240),screenHeight-1);
                        }
                        moveHandle(p,upper);manager.updateViewLayout(v,p);
                        positionToggle();drawing.invalidate();
                        clearPosition();
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        settings.saveGrid(frame,screenWidth,screenHeight);
                        return true;
                    default:return true;
                }
            }
        });
        add(knob,p);
    }
    private void moveHandle(WindowManager.LayoutParams p,boolean upper){
        p.x=clamp((upper?frame.left:frame.right)-p.width/2,0,screenWidth-p.width);
        p.y=clamp((upper?frame.top:frame.bottom)-p.height/2,0,screenHeight-p.height);
    }
    private void positionToggle(){
        if(toggleZone==null)return;
        // Keep the ENTIRE bar above the stone silhouettes (roughly half a cell
        // above the top intersection), even when the user moves the board frame.
        float cell=Math.min(frame.width(),frame.height())/(float)(boardSize-1);
        int stoneTop=frame.top-Math.round(cell*.50f);
        int barBottom=stoneTop-dp(4);
        if(barBottom<toggleParams.height){
            toggleZone.setVisibility(View.GONE);
            return;
        }
        toggleParams.x=clamp(frame.centerX()-toggleParams.width/2,0,screenWidth-toggleParams.width);
        toggleParams.y=barBottom-toggleParams.height;
        toggleZone.setVisibility(View.VISIBLE);
        updateToggle();
        if(toggleZone.getParent()!=null)manager.updateViewLayout(toggleZone,toggleParams);
    }
    private void updateToggle(){
        if(toggleZone!=null){
            // Both states stay green, so the control is always discoverable.
            toggleZone.setBackground(round(shown?0xee13875e:0xee426c58,dp(8)));
            toggleZone.setText(shown?"評価表示 ON":"評価表示 OFF");
            toggleZone.setContentDescription(shown?"評価値を非表示にする":"評価値を表示する");
        }
    }
    private void readFrame(ImageReader source){
        Rect snapshot=captureFrame;
        try(Image image=source.acquireLatestImage()){
            if(image==null||snapshot==null)return;
            long now=SystemClock.elapsedRealtime();
            if(now-lastSample<TICK_MS)return;
            lastSample=now;
            try{
                BoardRecognizer.Position p=BoardRecognizer.read(image,snapshot,boardSize);
                ui.post(()->{if(snapshot==captureFrame)received(p);});
            }catch(BoardRecognizer.RecognitionException e){
                String detail="image="+image.getWidth()+"x"+image.getHeight()
                    +", frame="+snapshot.toShortString()+", "+e.detail;
                frameRejected(snapshot,e.getMessage(),detail,null);
            }
        }catch(RuntimeException e){
            frameRejected(snapshot,"画面の取得に失敗しました。画面共有を再開始してください",
                "Cannot read captured image",e);
        }
    }
    private void frameRejected(Rect snapshot,String text,String detail,RuntimeException error){
        if(snapshot==null)return;
        ui.post(()->{
            if(snapshot!=captureFrame)return;
            pending=null;
            confirmations=0;
            if(++misses==1)Log.w(TAG,detail,error);
            if(misses==6)clearPosition();
            if(misses>=6)message(text);
        });
    }
    private void received(BoardRecognizer.Position p){
        misses=0;
        if(!p.sameStones(pending)){
            pending=p;confirmations=1;return;
        }
        if(++confirmations<2)return;
        int turn=turnOverride!=BoardRecognizer.UNKNOWN?turnOverride:
            BoardRecognizer.inferTurn(stable,p);
        if(turn==BoardRecognizer.UNKNOWN){
            // Never leave scores from a DIFFERENT position on screen.
            if(!p.sameStones(stable)){
                Log.d(TAG,"Board recognized; turn unknown");
                generation++;
                if(task!=null)task.cancel(!settings.preferGpu());
                result=null;evaluated=null;drawing.invalidate();
            }
            // Retain this snapshot so a later single-stone transition can infer turn.
            stable=p;message("手番が不明です。次の一手を待つか手番を選んでください");
            return;
        }
        BoardRecognizer.Position next=new BoardRecognizer.Position(p.stones,p.last,turn);
        if(next.same(stable))return;
        stable=next;
        Log.d(TAG,"Board recognized: last="+(p.last<0?"none":(p.last%p.size+1)+","+(p.last/p.size+1))
            +", turn="+(turn==BoardRecognizer.BLACK?"black":"white"));
        if(settings.auto()&&shown&&problem==null)analyze(next);
        else {
            generation++;if(task!=null)task.cancel(!settings.preferGpu());
            result=null;evaluated=null;drawing.invalidate();
            showRecognizedTurn(turn);
        }
    }
    private void showRecognizedTurn(int turn){
        String side=turn==BoardRecognizer.BLACK?"黒番":"白番";
        message("盤面認識済み · "+side+(shown?" · 自動解析停止中":" · 評価表示 OFF"));
    }
    private void analyze(BoardRecognizer.Position p){
        generation++;
        final int expected=generation;
        if(task!=null)task.cancel(!settings.preferGpu());
        final int[] local=problem==null?null:problem.clone();
        evaluated=null;
        result=null;drawing.invalidate();
        if(local!=null&&(local[4]<0||local[4]>=p.stones.length||p.stones[local[4]]==BoardRecognizer.EMPTY)){
            message("対象石がありません。詰碁範囲を再指定してください");return;
        }
        message(local==null?"KataGoで解析中…":"詰碁を解析中…");
        task=engine.submit(()->{
            try{
                KataGoClient.Result computed=analysisEngine.analyze(p,p.turn,local);
                ui.post(()->{
                    if(generation!=expected)return;
                    evaluated=p;result=computed;drawing.invalidate();
                    String color=p.turn==BoardRecognizer.BLACK?"黒":"白";
                    String performance=computed.cached?" / キャッシュ":computed.searchMillis>0
                        ?String.format(Locale.JAPAN," / %d回 %.1f秒 (%.0f回/s)",computed.rootVisits,
                            computed.searchMillis/1000.0,computed.rootVisits*1000.0/computed.searchMillis):"";
                    if(local!=null&&!computed.moves.isEmpty()){
                        KataGoClient.Candidate best=computed.moves.get(0);
                        boolean save=p.stones[local[4]]==p.turn;
                        message(String.format(Locale.JAPAN,"詰碁 %s · %s %+.2f / %s",
                            color,save?"生存指標":"捕獲指標",best.localScore,best.pv)+performance);
                    }else message(String.format(Locale.JAPAN,"%s番 勝率 %.1f%% / 形勢 %+.1f目",
                        color,computed.winrate*100,computed.score)+performance);
                });
            }catch(Exception e){
                ui.post(()->{
                    if(generation!=expected)return;
                    Log.w(TAG,"KataGo analysis failed",e);
                    message("解析エラー: "+(e.getMessage()==null?"接続を確認":e.getMessage()));
                });
            }
        });
    }
    private void clearPosition(){
        pending=null;stable=null;confirmations=0;
        generation++;if(task!=null)task.cancel(!settings.preferGpu());
        result=null;evaluated=null;
        if(drawing!=null)drawing.invalidate();
    }
    private void message(String text){if(status!=null&&!text.contentEquals(status.getText()))status.setText(text);}
    private GradientDrawable round(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(radius);return d;
    }
    private int dp(int x){return Math.round(x*overlayContext.getResources().getDisplayMetrics().density);}
    private float dp(float x){return x*overlayContext.getResources().getDisplayMetrics().density;}
    private static int clamp(int v,int min,int max){return Math.max(min,Math.min(max,v));}

    @Override public void onConfigurationChanged(Configuration c){
        super.onConfigurationChanged(c);
        if(manager!=null){
            Rect r=manager.getMaximumWindowMetrics().getBounds();
            if(r.width()!=screenWidth||r.height()!=screenHeight)stopSelf();
        }
    }
    @Override public void onDestroy(){
        captureFrame=null;
        generation++;if(task!=null)task.cancel(true);engine.shutdownNow();
        // A blocking GTP read must not run on the main thread during teardown.
        // Stop the native process from the existing worker when possible.
        GoAnalysisEngine retired = analysisEngine;
        if(retired!=null){
            Thread shutdown=new Thread(retired::close,"katago-overlay-shutdown");
            shutdown.setDaemon(true);shutdown.start();
        }
        if(reader!=null){reader.setOnImageAvailableListener(null,null);reader.close();reader=null;}
        if(virtualDisplay!=null){virtualDisplay.release();virtualDisplay=null;}
        if(projection!=null){projection.unregisterCallback(projectionCallback);projection.stop();projection=null;}
        if(captureThread!=null)captureThread.quitSafely();
        if(manager!=null)for(View view:windows)manager.removeViewImmediate(view);
        windows.clear();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private final class BoardDraw extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF chip=new RectF();
        private final int[] origin=new int[2];
        BoardDraw(Context c){super(c);setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);}
        @Override protected void onDraw(Canvas canvas){
            super.onDraw(canvas);
            getLocationOnScreen(origin);
            canvas.save();canvas.translate(-origin[0],-origin[1]);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(1.5f));
            paint.setColor(0xff40e080);
            canvas.drawRect(frame,paint);
            if(problem!=null){
                float dx=frame.width()/(float)(boardSize-1),dy=frame.height()/(float)(boardSize-1);
                paint.setColor(0xfff7b94a);
                canvas.drawRect(frame.left+(problem[0]-.44f)*dx,frame.top+(problem[1]-.44f)*dy,
                    frame.left+(problem[2]+.44f)*dx,frame.top+(problem[3]+.44f)*dy,paint);
            }
            canvas.restore();
            if(!shown||result==null||evaluated==null)return;
            canvas.save();canvas.translate(-origin[0],-origin[1]);
            float sx=frame.width()/(float)(boardSize-1),sy=frame.height()/(float)(boardSize-1);
            int max=Math.min(settings.candidates(),result.moves.size());
            for(int i=0;i<max;i++){
                KataGoClient.Candidate move=result.moves.get(i);
                if(move.index<0||move.index>=evaluated.stones.length||evaluated.stones[move.index]!=BoardRecognizer.EMPTY)continue;
                int row=move.index/evaluated.size,col=move.index%evaluated.size;
                float cx=frame.left+col*sx,cy=frame.top+row*sy;
                // Keep markers INSIDE the recognizer's 0.325-grid sampling annulus.
                // Otherwise MediaProjection may re-read our overlay as stones.
                float radius=Math.min(sx,sy)*.24f;
                int shade=i==0?0xff0f815c:0xff213a55;
                int alpha=Math.round(settings.opacity()*2.55f);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor((alpha<<24)|(shade&0xffffff));
                canvas.drawCircle(cx,cy,radius,paint);
                paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(2f));
                paint.setColor(i==0?0xff48f6ab:0xfffbd38c);
                canvas.drawCircle(cx,cy,radius,paint);
                paint.setStyle(Paint.Style.FILL);paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setTextAlign(Paint.Align.CENTER);paint.setColor(Color.WHITE);
                int metric=settings.metric();
                float textScale=settings.fontScalePercent()/100f;
                if(problem!=null&&Double.isFinite(move.localScore)){
                    drawFittedText(canvas,String.format(Locale.JAPAN,"%+.2f",move.localScore),cx,cy+.07f*sy,
                        Math.min(dp(13f),sy*.20f)*textScale,radius);
                    continue;
                }
                if(metric==0||metric==2){
                    String win=String.format(Locale.JAPAN,"%.0f%%",move.winrate*100);
                    drawFittedText(canvas,win,cx,cy+(metric==2?-.025f: .07f)*sy,
                        Math.min(dp(13f),sy*.20f)*textScale,radius);
                }
                if(metric==1||metric==2){
                    String score=String.format(Locale.JAPAN,"%+.1f",move.score);
                    drawFittedText(canvas,score,cx,cy+(metric==2?.17f:.06f)*sy,
                        Math.min(dp(12f),sy*.18f)*textScale,radius);
                }
            }
            canvas.restore();
        }

        // Keep large user-selected text within the marker, avoiding the
        // screenshot recognizer's sampling annulus outside the marker.
        private void drawFittedText(Canvas canvas,String label,float x,float y,
                float requestedSize,float markerRadius){
            paint.setTextSize(requestedSize);
            float measured=paint.measureText(label);
            float availableWidth=markerRadius*1.9f;
            if(measured>availableWidth&&measured>0f)
                paint.setTextSize(requestedSize*availableWidth/measured);
            canvas.drawText(label,x,y,paint);
        }
    }
}
