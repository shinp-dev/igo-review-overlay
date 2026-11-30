package com.shinpstudio.igoreview;

import android.content.Context;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline ARM64 KataGo. The APK contains an upstream compiled GTP executable
 * in nativeLibraryDir and a verified official g170 neural network in assets.
 * Java only communicates via GTP; KataGo owns the actual board search.
 */
final class NativeGoAnalysisEngine implements GoAnalysisEngine {
    private static final String TAG = "NativeKataGo";
    private static final String NETWORK_SHA256 =
        "f57fddf4672364d385d6ab177364ab819810d1123e229cb2649c4f337a2160b1";
    private static final String NETWORK_9X9_SHA256 =
        "a1298ce1adc1dad7bd868ca962b2384cc8388ed373a00e6bae1114fa6f9e2d61";
    private static final Pattern INFO = Pattern.compile("(?:^|\\s)info\\s+move\\s+");
    private static final Pattern VALUE = Pattern.compile("(?:^|\\s)%s\\s+([^\\s]+)");
    private final Context context;
    private final AppSettings settings;
    private BlockingQueue<String> outputLines = new LinkedBlockingQueue<>();
    private Process process;
    private OutputStreamWriter writer;
    private volatile boolean closed;
    private int commandId,startedSize;
    private String startedConfig="";
    private final Map<String,KataGoClient.Result> cache = new LinkedHashMap<String,KataGoClient.Result>(32,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,KataGoClient.Result> eldest) {
            return size()>128;
        }
    };

    static String backendExecutable(int backend) {
        return backend==1?"libkatago_opencl.so":backend==2?"libkatago_clvk.so":"libkatago.so";
    }
    static boolean hasBackend(Context context,int backend) {
        File dir=new File(context.getApplicationInfo().nativeLibraryDir);
        File f=new File(dir,backendExecutable(backend));
        return f.isFile()&&f.canExecute()&&(backend!=2||new File(dir,"libOpenCL.so").isFile());
    }
    static boolean hasGpuBinary(Context context) {return hasBackend(context,1);}

    static String configurePolicy(String config,int policy) {
        int normalized=AppSettings.normalizePolicy(policy);
        double[][] weights={{1.0,.10,.30},{.75,.20,.40},{.50,.30,.50}};
        String[] keys={"winLossUtilityFactor","staticScoreUtilityFactor","dynamicScoreUtilityFactor"};
        for(int i=0;i<keys.length;i++) {
            String key="(?m)^\\s*"+keys[i]+"\\s*=.*$";
            String value=keys[i]+" = "+weights[normalized][i];
            if(Pattern.compile(key).matcher(config).find()) config=config.replaceFirst(key,value);
            else config+=(config.endsWith("\n")?"":"\n")+value+"\n";
        }
        return config;
    }

    static String cacheKey(BoardRecognizer.Position p,int side,String config,int visits,int candidates) {
        return p.size+":"+side+":"+Arrays.toString(p.stones)+":"+config+":"+visits+":"+candidates;
    }

    private String engineConfigKey(int size) {
        return size+":"+settings.searchThreads()+":"+AppSettings.effectiveModelChoice(size,settings.modelChoice())
            +":"+settings.customModelHash()+":"+settings.policy()+":"+settings.backend()
            +":"+settings.gpuFp16()+":"+settings.gpuBatch();
    }

    NativeGoAnalysisEngine(Context context, AppSettings settings) {
        this.context = context.getApplicationContext();
        this.settings = settings;
    }

    static String sgfFor(BoardRecognizer.Position position, int toPlay) {
        if ((position.size != 9 && position.size != 13) ||
                (toPlay != BoardRecognizer.BLACK && toPlay != BoardRecognizer.WHITE))
            throw new IllegalArgumentException("Invalid board position");
        StringBuilder sgf = new StringBuilder("(;GM[1]FF[4]SZ[").append(position.size).append("]KM[7]RU[Chinese]PL[");
        sgf.append(toPlay == BoardRecognizer.BLACK ? "B" : "W").append("]");
        for (int color : new int[]{BoardRecognizer.BLACK, BoardRecognizer.WHITE}) {
            sgf.append(color == BoardRecognizer.BLACK ? "AB" : "AW");
            int before = sgf.length();
            for (int i = 0; i < position.stones.length; i++) {
                if (position.stones[i] == color)
                    sgf.append('[').append((char)('a' + i % position.size))
                        .append((char)('a' + i / position.size)).append(']');
                else if (position.stones[i] != BoardRecognizer.EMPTY
                        && position.stones[i] != BoardRecognizer.BLACK
                        && position.stones[i] != BoardRecognizer.WHITE)
                    throw new IllegalArgumentException("Invalid stone color");
            }
            if (before == sgf.length()) sgf.setLength(sgf.length() - 2);
        }
        return sgf.append(")").toString();
    }

    @Override public synchronized KataGoClient.Result analyze(
            BoardRecognizer.Position board, int toPlay) throws Exception {
        return analyze(board,toPlay,null);
    }

    @Override public synchronized KataGoClient.Result analyze(BoardRecognizer.Position board,int toPlay,int[] problem) throws Exception {
        if (closed) throw new IllegalStateException("解析エンジンは終了済みです");
        String configKey=engineConfigKey(board.size);
        int visits=settings.visits(), candidates=settings.candidates();
        String cacheKey=cacheKey(board,toPlay,configKey,visits,candidates)+":"+Arrays.toString(problem);
        if(settings.cacheResults()) {
            KataGoClient.Result saved=cache.get(cacheKey);
            if(saved!=null)return saved.withTiming(0,true);
        } else cache.clear();
        long start=android.os.SystemClock.elapsedRealtime();
        ensureStarted(board.size);
        File position = new File(context.getNoBackupFilesDir(), "current-position.sgf");
        Files.write(position.toPath(), sgfFor(board, toPlay).getBytes(StandardCharsets.UTF_8));
        command("loadsgf " + position.getAbsolutePath(), 12);
        command("kata-set-param maxVisits " + visits, 12);
        long searchStart=android.os.SystemClock.elapsedRealtime();
        // This command does not play a move. It emits analysis and a final
        // 'play <move>' marker. Visit budget is capped by config maxTime.
        String extra="";
        int count=candidates;
        if(problem!=null){
            String allowed=problemMoves(board.size,problem);
            // Restrict both colors for up to 200 plies. Pass remains possible.
            extra=" allow B "+allowed+" 200 allow W "+allowed+" 200 movesOwnership true";
            count=Math.min(24,(problem[2]-problem[0]+1)*(problem[3]-problem[1]+1));
        }
        String result = command("kata-search_analyze " +
            (toPlay == BoardRecognizer.BLACK ? "B" : "W") +
            " 100 maxmoves " + count + " rootInfo true"+extra, 45);
        long elapsed=android.os.SystemClock.elapsedRealtime()-searchStart;
        KataGoClient.Result parsed=(problem==null?parseAnalysis(result,candidates,board.size):
            parseProblem(result,candidates,board,problem)).withTiming(elapsed,false);
        Log.i(TAG,"visits="+parsed.rootVisits+" requested="+visits+" searchMs="+elapsed+
            " totalMs="+(android.os.SystemClock.elapsedRealtime()-start));
        // Do not freeze an incomplete (time-limited) search in the result cache.
        if(settings.cacheResults()&&parsed.rootVisits>=visits)cache.put(cacheKey,parsed);
        return parsed;
    }

    private void ensureStarted(int size) throws Exception {
        String configKey=engineConfigKey(size);
        if (process != null && process.isAlive() && startedSize==size&&startedConfig.equals(configKey)) return;
        stopProcess();
        File root = new File(context.getNoBackupFilesDir(), "katago");
        if (!root.exists() && !root.mkdirs())
            throw new IllegalStateException("KataGo作業フォルダを作成できません");
        File config = new File(root, "gtp.cfg");
        File network = new File(root, "model.bin.gz");
        copyAsset("katago/gtp.cfg", config);
        // Never modify the APK's config; override its thread count in a private copy.
        byte[] configBytes = Files.readAllBytes(config.toPath());
        String configured = configureSearchThreads(
            new String(configBytes, StandardCharsets.UTF_8), settings.searchThreads());
        configured=configurePolicy(configured,settings.policy());
        configured+="\ndefaultBoardSize = "+size+"\n";
        configured=configured.replace("analysisPVLen = 1","analysisPVLen = 12");
        if(settings.preferGpu()) {
            if(!hasBackend(context,settings.backend()))throw new IllegalStateException("GPU版KataGoが未同梱です。CPUを選択してください");
            int batch=settings.gpuBatch()==0?Math.max(2,settings.searchThreads()/2):settings.gpuBatch();
            configured=configured.replace("nnMaxBatchSize = 1","nnMaxBatchSize = "+batch);
            configured+="\nopenclUseFP16 = "+(settings.gpuFp16()?"auto":"false")+"\n";
        }
        Files.write(config.toPath(), configured.getBytes(StandardCharsets.UTF_8));
        int modelChoice=AppSettings.effectiveModelChoice(size,settings.modelChoice());
        if(modelChoice==0){
            network=installBundledModel(root, "model.bin.gz",
                "katago/model.bin.gz.asset", NETWORK_SHA256);
        }else if(modelChoice==1){
            network=installBundledModel(root, "model-9x9.bin.gz",
                "katago/kata9x9.bin.gz.asset", NETWORK_9X9_SHA256);
        }else{
            network=new File(root, "custom-model.bin.gz");
            if(!network.isFile()||!settings.customModelHash().equals(sha256(network)))
                throw new IllegalStateException("取り込んだモデルが見つからないか破損しています");
        }
        File nativeExecutable = new File(context.getApplicationInfo().nativeLibraryDir, backendExecutable(settings.backend()));
        if (!nativeExecutable.isFile())
            throw new IllegalStateException("KataGo本体がAPKにありません。ネイティブ同梱版APKを使用してください");
        ProcessBuilder builder = new ProcessBuilder(nativeExecutable.getAbsolutePath(),
            "gtp", "-config", config.getAbsolutePath(), "-model", network.getAbsolutePath());
        builder.directory(root);
        if(settings.preferGpu()){
            File tuningHome=new File(root,settings.backend()==1?"opencl":"clvk");
            if(!tuningHome.isDirectory()&&!tuningHome.mkdirs())throw new IllegalStateException("GPU作業フォルダを作成できません");
            builder.environment().put("HOME",tuningHome.getAbsolutePath());
            // Keep the vendor and Vulkan OpenCL implementations isolated.
            String vendor="/vendor/lib64:/vendor/lib64/egl:/odm/lib64";
            builder.environment().put("LD_LIBRARY_PATH",settings.backend()==1?vendor:
                context.getApplicationInfo().nativeLibraryDir);
        }
        builder.redirectErrorStream(false);
        process = builder.start();
        writer = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
        Process running = process;
        BlockingQueue<String> sessionLines=new LinkedBlockingQueue<>();
        outputLines=sessionLines;
        Thread stdout = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    running.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) sessionLines.offer(line);
            } catch (Exception e) { Log.w(TAG, "KataGo stdout failed", e); }
            finally { sessionLines.offer("!ENGINE_EXIT!"); }
        }, "katago-gtp-reader");
        stdout.setDaemon(true);
        stdout.start();
        Thread stderr = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    running.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) Log.d(TAG, line);
            } catch (Exception ignored) { }
        }, "katago-stderr-reader");
        stderr.setDaemon(true);
        stderr.start();
        try {
            command("boardsize "+size, settings.preferGpu()?600:90); // Model loading can be slow on first start.
            command("kata-set-rules chinese", 12);
            command("komi 7", 12);
            startedSize=size;
            startedConfig=configKey;
        } catch (Exception e) {
            stopProcess();
            throw e;
        }
    }

    static String configureSearchThreads(String baseConfig, int threads) {
        int normalized=AppSettings.normalizeSearchThreads(threads);
        String setting="numSearchThreads = "+normalized;
        String key= "(?m)^\\s*numSearchThreads\\s*=.*$";
        if(Pattern.compile(key).matcher(baseConfig).find())
            return baseConfig.replaceFirst(key,setting);
        return baseConfig+(baseConfig.endsWith("\n")?"":"\n")+setting+"\n";
    }

    private File installBundledModel(File root,String name,String asset,String expected) throws Exception {
        File output=new File(root,name);
        if(output.isFile()&&expected.equals(sha256(output)))return output;
        File staging=new File(root,name+".partial");
        try {
            copyAsset(asset,staging);
            if(!expected.equals(sha256(staging)))
                throw new IllegalStateException("KataGoモデルのSHA-256検証に失敗しました: "+name);
            if(output.exists()&&!output.delete())
                throw new IllegalStateException("古いKataGoモデルを更新できません: "+name);
            if(!staging.renameTo(output))
                throw new IllegalStateException("KataGoモデルを保存できません: "+name);
            return output;
        } finally { staging.delete(); }
    }

    private void copyAsset(String asset, File output) throws Exception {
        try (InputStream input = context.getAssets().open(asset);
             FileOutputStream out = new FileOutputStream(output)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) >= 0) out.write(buffer, 0, count);
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[65536]; int n;
            while ((n = in.read(buffer)) != -1) md.update(buffer, 0, n);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : md.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }

    /**
     * Exactly one command is in-flight. A reader thread handles GTP stdout
     * and lets this worker fail fast on death, cancellation, or a timeout.
     */
    private String command(String command, int timeoutSeconds) throws Exception {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedException("解析がキャンセルされました");
        if (process == null || !process.isAlive())
            throw new IllegalStateException("KataGoが終了しました");
        outputLines.clear();
        int id = ++commandId;
        writer.write(id + " " + command + "\n");
        writer.flush();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean receivedHeader = false, failed = false;
        StringBuilder answer = new StringBuilder();
        try {
            while (true) {
                long remaining = until - System.nanoTime();
                if (remaining <= 0) throw new IllegalStateException("KataGo解析が時間切れです");
                String line = outputLines.poll(remaining, TimeUnit.NANOSECONDS);
                if (line == null || "!ENGINE_EXIT!".equals(line))
                    throw new IllegalStateException("KataGoプロセスが異常終了しました");
                if (!receivedHeader) {
                    if (line.startsWith("=" + id) || line.startsWith("?" + id)) {
                        receivedHeader = true;
                        failed = line.startsWith("?" + id);
                        String suffix = line.substring(1 + String.valueOf(id).length());
                        answer.append(suffix.trim()).append('\n');
                    }
                    continue;
                }
                if (line.isEmpty()) {
                    if (failed) throw new IllegalStateException("KataGo GTP: " + answer.toString().trim());
                    return answer.toString();
                }
                answer.append(line).append('\n');
            }
        } catch (InterruptedException | RuntimeException error) {
            stopProcess();
            throw error;
        }
    }

    private static double number(String part, String key, double fallback) {
        Matcher m = Pattern.compile(String.format(
            java.util.Locale.ROOT, VALUE.pattern(), Pattern.quote(key))).matcher(part);
        if (m.find()) {
            try { return Double.parseDouble(m.group(1)); }
            catch (NumberFormatException ignored) { }
        }
        return fallback;
    }

    static KataGoClient.Result parseAnalysis(String response, int count) {
        return parseAnalysis(response,count,9);
    }
    static KataGoClient.Result parseAnalysis(String response,int count,int size){
        // KataGo emits one or more 'info move ...' sections. Later updates
        // replace earlier sections for the same move. 'pass' has no grid label.
        Matcher segments = INFO.matcher(response);
        List<int[]> ranges = new ArrayList<>();
        while (segments.find()) ranges.add(new int[]{segments.start(), segments.end()});
        Map<Integer, ParsedMove> best = new HashMap<>();
        for (int i = 0; i < ranges.size(); i++) {
            String chunk = response.substring(ranges.get(i)[1],
                i + 1 < ranges.size() ? ranges.get(i + 1)[0] : response.length());
            String[] tokens = chunk.trim().split("\\s+");
            if (tokens.length == 0) continue;
            int index = KataGoClient.parseCoordinate(tokens[0],size);
            if (index < 0) continue;
            int visits = (int) number(chunk, "visits", 0);
            double winrate = number(chunk, "winrate", Double.NaN);
            double score = number(chunk, "scoreLead", Double.NaN);
            int order = (int) number(chunk, "order", 9999);
            if (!Double.isFinite(winrate) || !Double.isFinite(score)) continue;
            best.put(index, new ParsedMove(index, visits, winrate, score, order));
        }
        List<ParsedMove> sorted = new ArrayList<>(best.values());
        sorted.sort(Comparator.comparingInt(a -> a.order));
        List<KataGoClient.Candidate> candidates = new ArrayList<>();
        for (ParsedMove p : sorted) {
            if (candidates.size() >= count) break;
            candidates.add(new KataGoClient.Candidate(p.index, p.visits, p.winrate, p.score));
        }
        if (candidates.isEmpty())
            throw new IllegalStateException("KataGoから候補手が返りませんでした");
        int rootAt = response.lastIndexOf("rootInfo ");
        if (rootAt < 0) throw new IllegalStateException("KataGoのrootInfoを取得できませんでした");
        String rootChunk = response.substring(rootAt);
        double rootWin = number(rootChunk, "winrate", Double.NaN);
        double rootScore = number(rootChunk, "scoreLead", Double.NaN);
        if (!Double.isFinite(rootWin) || !Double.isFinite(rootScore))
            throw new IllegalStateException("KataGoのルート評価値が不正です");
        int rootVisits=(int)number(rootChunk,"visits",0);
        return new KataGoClient.Result(candidates,rootWin,rootScore,rootVisits,0,false);
    }

    static String coordinate(int index,int size){
        return ""+"ABCDEFGHJKLMN".charAt(index%size)+(size-index/size);
    }
    // A single isolated problem: automatically include all stones and two
    // extra intersections on each side for liberties, eyes and approach moves.
    // The fifth element -1 means evaluate all original stones, not one chain.
    static int[] automaticProblem(BoardRecognizer.Position board){
        int l=board.size,t=board.size,r=-1,b=-1;
        for(int i=0;i<board.stones.length;i++){
            if(board.stones[i]!=BoardRecognizer.BLACK&&board.stones[i]!=BoardRecognizer.WHITE)continue;
            int x=i%board.size,y=i/board.size;
            l=Math.min(l,x);r=Math.max(r,x);t=Math.min(t,y);b=Math.max(b,y);
        }
        if(r<0)return null;
        int pad=2;
        return new int[]{Math.max(0,l-pad),Math.max(0,t-pad),
            Math.min(board.size-1,r+pad),Math.min(board.size-1,b+pad),-1};
    }
    static String problemMoves(int size,int[] p){
        if(p.length!=5||p[0]<0||p[1]<0||p[2]>=size||p[3]>=size||p[0]>p[2]||p[1]>p[3])
            throw new IllegalArgumentException("詰碁範囲が不正です");
        StringBuilder out=new StringBuilder();
        for(int y=p[1];y<=p[3];y++)for(int x=p[0];x<=p[2];x++){
            if(out.length()>0)out.append(',');
            out.append(coordinate(y*size+x,size));
        }
        // Allow passing, including when the local area is exhausted.
        return out.append(",pass").toString();
    }
    static boolean inProblem(int i,int size,int[] p){
        return i>=0&&i<size*size&&i%size>=p[0]&&i%size<=p[2]&&i/size>=p[1]&&i/size<=p[3];
    }
    static List<Integer> targetGroup(BoardRecognizer.Position board,int target){
        List<Integer> group=new ArrayList<>();
        if(target<0||target>=board.stones.length||board.stones[target]==BoardRecognizer.EMPTY)return group;
        int size=board.size,color=board.stones[target];
        boolean[] seen=new boolean[board.stones.length];
        group.add(target);seen[target]=true;
        for(int k=0;k<group.size();k++){
            int i=group.get(k),x=i%size,y=i/size;
            int[] neighbors={x>0?i-1:-1,x+1<size?i+1:-1,y>0?i-size:-1,y+1<size?i+size:-1};
            for(int j:neighbors)if(j>=0&&!seen[j]&&board.stones[j]==color){seen[j]=true;group.add(j);}
        }
        return group;
    }
    static KataGoClient.Result parseProblem(String response,int count,BoardRecognizer.Position board,int[] problem){
        // Use only the final complete report, not stale candidates from earlier iterations.
        String last="";
        for(String line:response.split("\\r?\\n"))if(line.contains("rootInfo ")&&line.contains("info move "))last=line;
        if(last.isEmpty())throw new IllegalStateException("詰碁の解析結果がありません");
        KataGoClient.Result root=parseAnalysis(last,24,board.size);
        List<Integer> group=problem[4]>=0?targetGroup(board,problem[4]):new ArrayList<>();
        if(problem[4]<0)for(int i=0;i<board.stones.length;i++)
            if(inProblem(i,board.size,problem)&&(board.stones[i]==BoardRecognizer.BLACK||board.stones[i]==BoardRecognizer.WHITE))group.add(i);
        if(group.isEmpty())throw new IllegalStateException("詰碁の石がありません");
        List<KataGoClient.Candidate> local=new ArrayList<>();
        Matcher seg=INFO.matcher(last);
        List<int[]> ranges=new ArrayList<>();
        while(seg.find())ranges.add(new int[]{seg.start(),seg.end()});
        for(int k=0;k<ranges.size();k++){
            String chunk=last.substring(ranges.get(k)[1],k+1<ranges.size()?ranges.get(k+1)[0]:last.length());
            String[] tokens=chunk.trim().split("\\s+");
            int index=KataGoClient.parseCoordinate(tokens[0],board.size);
            if(!inProblem(index,board.size,problem))continue;
            int at=-1,pvAt=-1;
            for(int j=0;j<tokens.length;j++){
                if(tokens[j].equals("movesOwnership"))at=j+1;
                if(tokens[j].equals("pv"))pvAt=j+1;
            }
            if(at<0||tokens.length<at+board.size*board.size)continue;
            double score=0;
            try{for(int i:group)score+=Double.parseDouble(tokens[at+i]);}catch(NumberFormatException e){continue;}
            score/=group.size();
            if(!Double.isFinite(score))continue;
            StringBuilder pv=new StringBuilder();
            if(pvAt>=0)for(int j=pvAt;j<tokens.length&&j<pvAt+12;j++){
                if(KataGoClient.parseCoordinate(tokens[j],board.size)<0&&!tokens[j].equalsIgnoreCase("pass"))break;
                if(pv.length()>0)pv.append(' ');
                pv.append(tokens[j]);
            }
            double win=number(chunk,"winrate",Double.NaN),lead=number(chunk,"scoreLead",Double.NaN);
            int visits=(int)number(chunk,"visits",0);
            if(visits<=0||!Double.isFinite(win)||!Double.isFinite(lead))continue;
            local.add(new KataGoClient.Candidate(index,visits,win,lead,score,pv.toString()));
        }
        // Ownership is relative to the side to move. Positive favors that side.
        // In automatic mode average the ownership of all original stone locations,
        // rewarding saving own stones and capturing opposing stones.
        local.sort(Comparator.<KataGoClient.Candidate>comparingDouble(c->c.localScore).reversed()
            .thenComparing(Comparator.comparingInt((KataGoClient.Candidate c)->c.visits).reversed()));
        if(local.isEmpty())throw new IllegalStateException("範囲内の候補手がありません");
        return new KataGoClient.Result(local.subList(0,Math.min(count,local.size())),root.winrate,root.score,root.rootVisits,0,false);
    }

    private static final class ParsedMove {
        final int index, visits, order;
        final double winrate, score;
        ParsedMove(int index, int visits, double winrate, double score, int order) {
            this.index = index; this.visits = visits; this.winrate = winrate;
            this.score = score; this.order = order;
        }
    }

    private void stopProcess() {
        Process old = process;
        process = null; writer = null;
        outputLines.clear();
        if (old != null) {
            old.destroy();
            try { if (!old.waitFor(2, TimeUnit.SECONDS)) old.destroyForcibly(); }
            catch (InterruptedException e) { old.destroyForcibly(); Thread.currentThread().interrupt(); }
        }
    }

    @Override public synchronized void close() {
        closed = true; cache.clear(); stopProcess();
    }
}
