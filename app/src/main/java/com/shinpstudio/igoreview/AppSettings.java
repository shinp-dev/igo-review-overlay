package com.shinpstudio.igoreview;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;

final class AppSettings {
    private final SharedPreferences p;
    AppSettings(Context c) { p=c.getSharedPreferences("settings",Context.MODE_PRIVATE); }
    String endpoint(){return p.getString("endpoint","");}
    String token(){return p.getString("token","");}
    static int normalizePolicy(int value){return value==1||value==2?value:0;}
    int policy(){return normalizePolicy(p.getInt("search_policy",0));}
    void setPolicy(int value){p.edit().putInt("search_policy",normalizePolicy(value)).apply();}
    int backend(){int value=p.getInt("backend",p.getBoolean("prefer_gpu",false)?1:0);return value>=0&&value<=2?value:0;}
    void setBackend(int value){p.edit().putInt("backend",value>=0&&value<=2?value:0).apply();}
    boolean preferGpu(){return backend()!=0;}
    void setPreferGpu(boolean value){setBackend(value?1:0);}
    boolean gpuFp16(){return p.getBoolean("gpu_fp16_auto",true);}
    void setGpuFp16(boolean value){p.edit().putBoolean("gpu_fp16_auto",value).apply();}
    int gpuBatch(){int n=p.getInt("gpu_batch",0);return n==1||n==2||n==3||n==4||n==6||n==8?n:0;}
    void setGpuBatch(int value){p.edit().putInt("gpu_batch",value).apply();}
    boolean cacheResults(){return p.getBoolean("cache_results",true);}
    void setCacheResults(boolean value){p.edit().putBoolean("cache_results",value).apply();}
    int visits(){return p.getInt("visits",200);}
    static int normalizeSearchThreads(int value){return value==4||value==6?value:2;}
    int searchThreads(){return normalizeSearchThreads(p.getInt("search_threads",2));}
    void setSearchThreads(int value){p.edit().putInt("search_threads",normalizeSearchThreads(value)).apply();}
    int boardSize(){return p.getInt("board_size",9)==13?13:9;}
    void setBoardSize(int size){p.edit().putInt("board_size",size==13?13:9).apply();}
    static int effectiveModelChoice(int size,int choice){return size==13&&choice==1?0:choice;}
    // 0=small bundled network, 1=dedicated 9x9 bundled network, 2=user-imported network.
    int modelChoice(){
        int choice=p.getInt("model_choice",customModelHash().isEmpty()?0:2);
        return choice>=0&&choice<=2&&(choice!=2||!customModelHash().isEmpty())?choice:0;
    }
    void setModelChoice(int choice){
        if(choice<0||choice>2||(choice==2&&customModelHash().isEmpty()))choice=0;
        p.edit().putInt("model_choice",choice).apply();
    }
    String customModelHash(){return p.getString("custom_model_sha256","");}
    String customModelLabel(){return p.getString("custom_model_label","");}
    void setCustomModel(String sha,String label){
        p.edit().putString("custom_model_sha256",sha).putString("custom_model_label",label)
            .putInt("model_choice",2).apply();
    }
    void clearCustomModel(){
        p.edit().remove("custom_model_sha256").remove("custom_model_label")
            .putInt("model_choice",0).apply();
    }
    int candidates(){return p.getInt("candidates",3);}
    int metric(){return p.getInt("metric",0);}
    int opacity(){return p.getInt("opacity",85);}
    // 70%-150%, in 10% increments. The original display size is 100%.
    static int normalizeFontScale(int value){
        return Math.max(70,Math.min(150,Math.round(value/10f)*10));
    }
    int fontScalePercent(){return normalizeFontScale(p.getInt("font_scale_percent",100));}
    void setFontScalePercent(int value){
        p.edit().putInt("font_scale_percent",normalizeFontScale(value)).apply();
    }
    boolean auto(){return p.getBoolean("auto",true);}
    boolean show(){return p.getBoolean("show",true);}
    void show(boolean b){p.edit().putBoolean("show",b).apply();}
    void save(String endpoint,String token,int visits,int candidates,int metric,int opacity,boolean auto){
        p.edit().putString("endpoint",endpoint.trim()).putString("token",token.trim())
         .putInt("visits",visits).putInt("candidates",candidates)
         .putInt("metric",metric).putInt("opacity",opacity).putBoolean("auto",auto).apply();
    }
    Rect grid(int w,int h){
        String suffix=boardSize()==13?"13":"";
        if(!p.contains("gl"+suffix)){
            int d=Math.round(w*.875f),l=(w-d)/2,t=Math.round(h*.237f);
            return new Rect(l,t,l+d,t+d);
        }
        return new Rect(Math.round(p.getFloat("gl"+suffix,0)*w),Math.round(p.getFloat("gt"+suffix,0)*h),
            Math.round(p.getFloat("gr"+suffix,1)*w),Math.round(p.getFloat("gb"+suffix,1)*h));
    }
    void saveGrid(Rect r,int w,int h){
        String suffix=boardSize()==13?"13":"";
        p.edit().putFloat("gl"+suffix,(float)r.left/w).putFloat("gt"+suffix,(float)r.top/h)
          .putFloat("gr"+suffix,(float)r.right/w).putFloat("gb"+suffix,(float)r.bottom/h).apply();
    }
    void resetGrid(){String suffix=boardSize()==13?"13":"";p.edit().remove("gl"+suffix).remove("gt"+suffix).remove("gr"+suffix).remove("gb"+suffix).apply();}
}
