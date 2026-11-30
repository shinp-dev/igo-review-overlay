package com.shinpstudio.igoreview;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.*;
import android.graphics.Color;

public final class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST=1001;
    private static final int MODEL_REQUEST=1002;
    private final int[] gpuBatches={0,1,2,3,4,6,8};
    private final int[] visitValues={50,100,200,300,500,750,1000};
    private AppSettings settings;
    private Spinner visits,candidates,metric,model,power,boardSize,policy,backend,gpuPrecision,gpuBatch;
    private final java.util.List<Integer> backendIds=new java.util.ArrayList<>();
    private SeekBar opacity,fontSize;
    private Switch autoRefresh,cacheResults;
    private TextView modelStatus;
    private Button importModelButton;

    @Override public void onCreate(Bundle savedInstanceState){
        super.onCreate(savedInstanceState);
        settings=new AppSettings(this);
        ScrollView scroll=new ScrollView(this);
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16),dp(16),dp(16),dp(16));
        root.setBackgroundColor(0xfff6f1e8);
        scroll.addView(root);
        TextView heading=new TextView(this);
        heading.setText("囲碁レビュー");heading.setTextSize(26);heading.setTextColor(0xff32291c);heading.setTypeface(null,android.graphics.Typeface.BOLD);
        heading.setAccessibilityHeading(true);
        root.addView(heading);
        note(root,"終局後の振り返り用。囲碁クエストに重ねてKataGoの候補手を一手ずつ表示します。");
        section(root,"基本設定");
        boardSize=spinner(root,"盤面サイズ",new String[]{"9路（9×9）","13路（13×13）"},settings.boardSize()==13?1:0);
        section(root,"AIモデル・端末設定");
        note(root,"KataGo CPUエンジン、軽量モデル、9路専用モデルをAPKに同梱。PC・通信は不要です。13路で9路専用モデルを選んだ場合は軽量モデルに切り替えます。9路専用モデルは棋力重視ですが、処理時間・発熱・メモリ使用量が増える可能性があります。");
        model=spinner(root,"使用するAIモデル",modelOptions(),settings.modelChoice());
        modelStatus=new TextView(this);
        modelStatus.setTextSize(13);
        modelStatus.setPadding(0,dp(9),0,dp(5));
        root.addView(modelStatus);
        refreshModelStatus();
        importModelButton=new Button(this);
        importModelButton.setText("KataGoモデル (.bin.gz) を取り込む");
        importModelButton.setAllCaps(false);
        importModelButton.setOnClickListener(v->{
            Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("*/*");
            startActivityForResult(picker,MODEL_REQUEST);
        });
        root.addView(importModelButton,full());
        button(root,"取り込みモデルを解除（軽量に戻す）",()->{
            settings.clearCustomModel();
            refreshModelPicker();
        });
        section(root,"解析設定");
        backendIds.clear();
        java.util.List<String> names=new java.util.ArrayList<>();
        backendIds.add(0);names.add("CPU (Eigen)");
        if(NativeGoAnalysisEngine.hasBackend(this,1)){backendIds.add(1);names.add("GPU (OpenCL・試験版)");}
        if(NativeGoAnalysisEngine.hasBackend(this,2)){backendIds.add(2);names.add("GPU (Vulkan / clvk・試験版)");}
        backend=spinner(root,"推論バックエンド",names.toArray(new String[0]),Math.max(0,backendIds.indexOf(settings.backend())));
        note(root,"GPUは初回チューニングに時間がかかる場合があります。起動失敗時はCPUを選択してください。未同梱: "+
            (!backendIds.contains(1)?"OpenCL ":"")+(!backendIds.contains(2)?"clvk":""));
        gpuPrecision=spinner(root,"GPU演算精度",new String[]{"自動（FP16を検証して選択）","FP32固定"},settings.gpuFp16()?0:1);
        int batchIndex=0;
        for(int i=0;i<gpuBatches.length;i++)if(gpuBatches[i]==settings.gpuBatch())batchIndex=i;
        gpuBatch=spinner(root,"GPUバッチサイズ",new String[]{"自動","1","2","3","4","6","8"},batchIndex);
        note(root,"GPU専用設定。FP16はチューニング結果に従います。バッチを増やしても速くなるとは限りません。");
        policy=spinner(root,"探索方針",new String[]{"標準（KataGo標準）","バランス（試験設定）","目数重視（試験設定）"},settings.policy());
        note(root,"表示評価値だけでなく探索の勝敗・目数の重みを変更します。目数重視は黒白共通です。");
        cacheResults=new Switch(this);
        cacheResults.setText("解析済み局面を再利用");cacheResults.setChecked(settings.cacheResults());root.addView(cacheResults);
        power=spinner(root,"オーバーヒート設定（探索スレッド数）",
            new String[]{"通常：2スレッド","高負荷：4スレッド","最大負荷：6スレッド"},
            settings.searchThreads()==6?2:settings.searchThreads()==4?1:0);
        note(root,"高負荷・最大負荷は速度向上を保証しません。熱・電池消費が増える可能性があります。設定は次回の解析開始時に反映されます。");
        visits=spinner(root,"探索回数",new String[]{"軽量 50","軽量 100","標準 200","標準 300","高精度 500","高精度 750","高精度 1000"},visitIndex());
        candidates=spinner(root,"候補手の数",new String[]{"1手","2手","3手","4手","5手"},settings.candidates()-1);
        metric=spinner(root,"表示する評価値",new String[]{"勝率","目数差","勝率＋目数差"},settings.metric());
        autoRefresh=new Switch(this);
        autoRefresh.setText("局面変更時に自動更新");autoRefresh.setChecked(settings.auto());
        root.addView(autoRefresh);
        section(root,"表示・盤面位置");
        TextView opacityText=new TextView(this);
        root.addView(opacityText);
        opacity=new SeekBar(this);
        opacity.setMax(80);opacity.setProgress(Math.max(0,settings.opacity()-20));
        opacityText.setText("表示の不透明度: "+settings.opacity()+"%");
        opacity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar b,int v,boolean fromUser){
                opacityText.setText("表示の不透明度: "+(v+20)+"%");
            }
            @Override public void onStartTrackingTouch(SeekBar b){}
            @Override public void onStopTrackingTouch(SeekBar b){}
        });
        root.addView(opacity);
        TextView fontSizeText=new TextView(this);
        fontSizeText.setTextColor(Color.DKGRAY);
        root.addView(fontSizeText);
        fontSize=new SeekBar(this);
        fontSize.setMax(8); // 70%, 80%, ... 150%
        fontSize.setProgress((settings.fontScalePercent()-70)/10);
        fontSizeText.setText("評価値の文字サイズ: "+settings.fontScalePercent()+"%");
        fontSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar b,int value,boolean fromUser){
                fontSizeText.setText("評価値の文字サイズ: "+(70+value*10)+"%");
            }
            @Override public void onStartTrackingTouch(SeekBar b){}
            @Override public void onStopTrackingTouch(SeekBar b){}
        });
        root.addView(fontSize);
        button(root,"盤面枠の位置をリセット",()->{
            settings.setBoardSize(boardSize.getSelectedItemPosition()==1?13:9);
            settings.resetGrid();Toast.makeText(this,"次回開始時に枠を初期化します",Toast.LENGTH_SHORT).show();
        });
        note(root,"開始後、「枠調整」で左上・右下のハンドルを選択した路数の盤面の外周交点に合わせ、「調整完了」を押してください。盤面上の緑バーで評価値をオン／オフできます。");
        Button saveButton=button(root,"設定を保存",this::save);
        Button startButton=button(root,"盤面解析を開始",()->{
            save();
            if(!Settings.canDrawOverlays(this)){
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:"+getPackageName())));return;
            }
            stopService(new Intent(this,ReviewOverlayService.class));
            MediaProjectionManager mgr=getSystemService(MediaProjectionManager.class);
            startActivityForResult(mgr.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()),CAPTURE_REQUEST);
        });
        root.removeView(saveButton);root.removeView(startButton);
        groupCards(root);
        LinearLayout footer=new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setPadding(dp(16),dp(8),dp(16),dp(12));
        footer.setBackgroundColor(Color.WHITE);
        footer.setElevation(dp(3));
        footer.addView(saveButton,full());
        footer.addView(startButton,full());
        styleButton(saveButton,false);styleButton(startButton,true);
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xfff6f1e8);
        scroll.setFillViewport(true);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1f));
        page.addView(footer,full());
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        page.setOnApplyWindowInsetsListener((v,insets)->{
            android.graphics.Insets b=insets.getInsets(android.view.WindowInsets.Type.systemBars()|
                android.view.WindowInsets.Type.displayCutout());
            v.setPadding(b.left,b.top,b.right,0);
            footer.setPadding(dp(16),dp(8),dp(16),dp(12)+b.bottom);
            return insets;
        });
        setContentView(page);
        android.view.WindowInsetsController controller=getWindow().getInsetsController();
        if(controller!=null){
            int light=android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light,light);
        }
        page.requestApplyInsets();
    }
    private void refreshModelStatus(){
        if(modelStatus==null)return;
        String label=settings.customModelLabel();
        int choice=AppSettings.effectiveModelChoice(settings.boardSize(),settings.modelChoice());
        String active=choice==1?"同梱の9路専用 b18":choice==2?
            label+"（取り込み済み）":"同梱の軽量 g170 b6c96";
        modelStatus.setText("選択中: "+active+(choice!=settings.modelChoice()?"（13路用に自動切替）":""));
    }
    private String[] modelOptions(){
        if(settings.customModelHash().isEmpty())
            return new String[]{"軽量 g170 b6c96（高速）","9路専用 b18c384nbt（高精度・高負荷）"};
        return new String[]{"軽量 g170 b6c96（高速）","9路専用 b18c384nbt（高精度・高負荷）",
            "取り込みモデル: "+settings.customModelLabel()};
    }
    private void refreshModelPicker(){
        if(model!=null){
            model.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,modelOptions()));
            model.setSelection(settings.modelChoice());
        }
        refreshModelStatus();
    }
    private void importNetwork(Uri uri){
        importModelButton.setEnabled(false);
        modelStatus.setText("モデルを検証・保存しています…");
        Thread worker=new Thread(()->{
            try{
                ModelInstaller.Result installed=ModelInstaller.importModel(this,uri);
                settings.setCustomModel(installed.sha256,installed.label);
                runOnUiThread(()->{
                    if(!isDestroyed()){
                        importModelButton.setEnabled(true);
                        refreshModelPicker();
                        Toast.makeText(this,"モデルを保存しました",Toast.LENGTH_LONG).show();
                    }
                });
            }catch(Exception e){
                runOnUiThread(()->{
                    if(!isDestroyed()){
                        importModelButton.setEnabled(true);
                        refreshModelStatus();
                        Toast.makeText(this,"モデルの取り込みに失敗: "+e.getMessage(),Toast.LENGTH_LONG).show();
                    }
                });
            }
        },"import-katago-model");
        worker.setDaemon(true);worker.start();
    }
    private void save(){
        settings.save("", "",visitValues[visits.getSelectedItemPosition()],
            candidates.getSelectedItemPosition()+1,metric.getSelectedItemPosition(),
            opacity.getProgress()+20,autoRefresh.isChecked());
        settings.setPolicy(policy.getSelectedItemPosition());
        settings.setBackend(backendIds.get(Math.max(0,backend.getSelectedItemPosition())));
        settings.setGpuFp16(gpuPrecision.getSelectedItemPosition()==0);
        settings.setGpuBatch(gpuBatches[gpuBatch.getSelectedItemPosition()]);
        settings.setCacheResults(cacheResults.isChecked());
        settings.setFontScalePercent(70+fontSize.getProgress()*10);
        settings.setSearchThreads(new int[]{2,4,6}[power.getSelectedItemPosition()]);
        settings.setBoardSize(boardSize.getSelectedItemPosition()==1?13:9);
        settings.setModelChoice(model.getSelectedItemPosition());
        refreshModelStatus();
        Toast.makeText(this,"設定を保存しました",Toast.LENGTH_SHORT).show();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==MODEL_REQUEST&&result==RESULT_OK&&data!=null&&data.getData()!=null){
            importNetwork(data.getData());
            return;
        }
        if(request==CAPTURE_REQUEST&&result==RESULT_OK&&data!=null){
            startForegroundService(new Intent(this,ReviewOverlayService.class)
                .putExtra(ReviewOverlayService.EXTRA_CAPTURE,data));
            moveTaskToBack(true);
        }
    }
    private int visitIndex(){for(int i=0;i<visitValues.length;i++)if(visitValues[i]==settings.visits())return i;return 2;}
    private Spinner spinner(LinearLayout root,String title,String[] choices,int index){
        TextView label=new TextView(this);
        label.setText(title);label.setTextColor(0xff32291c);label.setTypeface(null,android.graphics.Typeface.BOLD);label.setPadding(0,dp(10),0,dp(3));root.addView(label);
        Spinner spin=new Spinner(this);
        spin.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,choices));
        spin.setSelection(Math.max(0,Math.min(choices.length-1,index)));
        spin.setMinimumHeight(dp(48));root.addView(spin,full());return spin;
    }
    private void section(LinearLayout root,String t){
        TextView v=new TextView(this);v.setText(t);v.setTextSize(19);v.setTextColor(0xff6c451b);v.setTypeface(null,android.graphics.Typeface.BOLD);v.setAccessibilityHeading(true);v.setTag("section");
        v.setPadding(0,0,0,dp(6));root.addView(v);
    }
    private void note(LinearLayout root,String t){
        TextView v=new TextView(this);v.setText(t);v.setTextSize(13);v.setTextColor(Color.DKGRAY);
        v.setPadding(0,dp(7),0,dp(9));root.addView(v);
    }
    private Button button(LinearLayout root,String t,Runnable fn){
        Button v=new Button(this);v.setAllCaps(false);v.setText(t);v.setOnClickListener(w->fn.run());
        root.addView(v,full());return v;
    }
    private android.graphics.drawable.GradientDrawable surface(int color,int radius){
        android.graphics.drawable.GradientDrawable d=new android.graphics.drawable.GradientDrawable();
        d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    private void styleButton(Button b,boolean primary){
        int accent=0xff78501f;
        b.setAllCaps(false);b.setMinHeight(dp(48));b.setStateListAnimator(null);b.setBackgroundTintList(null);
        b.setTextColor(primary?Color.WHITE:accent);
        b.setTypeface(null,android.graphics.Typeface.BOLD);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x3378501f),
            surface(primary?accent:0xfff5ead9,12),null));
        b.setPadding(dp(12),dp(10),dp(12),dp(10));
        if(b.getLayoutParams() instanceof LinearLayout.LayoutParams){
            ((LinearLayout.LayoutParams)b.getLayoutParams()).topMargin=dp(8);
        }
    }
    private void groupCards(LinearLayout root){
        java.util.ArrayList<android.view.View> views=new java.util.ArrayList<>();
        while(root.getChildCount()>0){android.view.View v=root.getChildAt(0);root.removeViewAt(0);views.add(v);}
        LinearLayout card=null;
        for(android.view.View v:views){
            if(card==null||"section".equals(v.getTag())){
                card=new LinearLayout(this);card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(surface(Color.WHITE,18));
                card.setPadding(dp(16),dp(16),dp(16),dp(16));
                LinearLayout.LayoutParams p=full();p.bottomMargin=dp(12);root.addView(card,p);
            }
            card.addView(v,full());
            if(v instanceof Button && !(v instanceof android.widget.CompoundButton))styleButton((Button)v,false);
            if(v instanceof android.widget.CompoundButton){
                ((android.widget.CompoundButton)v).setMinHeight(dp(48));
            }
        }
    }
    private LinearLayout.LayoutParams full(){
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private int dp(int d){return Math.round(d*getResources().getDisplayMetrics().density);}
}
