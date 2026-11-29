package com.shinpstudio.igoreview;
import static org.junit.Assert.*;
import org.junit.Test;

public class NativeGoEngineTest {
    @Test public void searchThreadsConfig(){
        String base="maxVisits = 200\nnumSearchThreads = 2\nmaxTime = 20\n";
        for(int count:new int[]{2,4,6}){
            String updated=NativeGoAnalysisEngine.configureSearchThreads(base,count);
            assertTrue(updated.contains("numSearchThreads = "+count+"\n"));
            assertEquals(1, updated.split("numSearchThreads =",-1).length-1);
            assertTrue(updated.contains("maxTime = 20"));
        }
        assertTrue(NativeGoAnalysisEngine.configureSearchThreads(base,32)
            .contains("numSearchThreads = 2"));
        String without="maxVisits = 200\n";
        String appended=NativeGoAnalysisEngine.configureSearchThreads(without,4);
        assertEquals("maxVisits = 200\nnumSearchThreads = 4\n",appended);
    }
    @Test public void policyAndCacheSettings() {
        String base="winLossUtilityFactor = 1.0\nmaxTime = 20\n";
        String balanced=NativeGoAnalysisEngine.configurePolicy(base,1);
        assertTrue(balanced.contains("winLossUtilityFactor = 0.75"));
        assertTrue(balanced.contains("staticScoreUtilityFactor = 0.2"));
        assertTrue(balanced.contains("dynamicScoreUtilityFactor = 0.4"));
        assertEquals(1,balanced.split("winLossUtilityFactor =", -1).length-1);
        assertTrue(NativeGoAnalysisEngine.configurePolicy(base,2).contains("winLossUtilityFactor = 0.5"));
        assertTrue(NativeGoAnalysisEngine.configurePolicy(base,-1).contains("winLossUtilityFactor = 1.0"));
        BoardRecognizer.Position p=new BoardRecognizer.Position(new int[81],-1,1);
        String k=NativeGoAnalysisEngine.cacheKey(p,1,"cpu:0",500,3);
        assertNotEquals(k,NativeGoAnalysisEngine.cacheKey(p,2,"cpu:0",500,3));
        assertNotEquals(k,NativeGoAnalysisEngine.cacheKey(p,1,"cpu:1",500,3));
        assertNotEquals(k,NativeGoAnalysisEngine.cacheKey(p,1,"cpu:0",300,3));
        assertNotEquals(k,NativeGoAnalysisEngine.cacheKey(p,1,"cpu:0",500,1));
    }
    @Test public void sgfEmptyBlack() {
        int[] grid = new int[81];
        BoardRecognizer.Position p = new BoardRecognizer.Position(grid, -1, BoardRecognizer.BLACK);
        assertEquals("(;GM[1]FF[4]SZ[9]KM[7]RU[Chinese]PL[B])",
            NativeGoAnalysisEngine.sgfFor(p, BoardRecognizer.BLACK));
    }
    @Test public void sgfCoordinatesAndWhiteTurn() {
        int[] grid = new int[81];
        grid[0] = BoardRecognizer.BLACK;
        grid[80] = BoardRecognizer.WHITE;
        BoardRecognizer.Position p = new BoardRecognizer.Position(grid, 80, BoardRecognizer.BLACK);
        String actual = NativeGoAnalysisEngine.sgfFor(p, BoardRecognizer.WHITE);
        assertTrue(actual.contains("PL[W]"));
        assertTrue(actual.contains("AB[aa]"));
        assertTrue(actual.contains("AW[ii]"));
    }
    @Test public void thirteenSgfAndAnalysis() {
        int[] grid=new int[169];grid[0]=1;grid[168]=2;
        BoardRecognizer.Position p=new BoardRecognizer.Position(grid,168,1);
        assertEquals("(;GM[1]FF[4]SZ[13]KM[7]RU[Chinese]PL[B]AB[aa]AW[mm])",NativeGoAnalysisEngine.sgfFor(p,1));
        String lines="info move N1 visits 90 winrate 0.75 scoreLead 4.1 order 0 rootInfo visits 90 winrate 0.7 scoreLead 3.0";
        assertEquals(168,NativeGoAnalysisEngine.parseAnalysis(lines,1,13).moves.get(0).index);
        assertEquals(0,AppSettings.effectiveModelChoice(13,1));
        assertEquals(1,AppSettings.effectiveModelChoice(9,1));
        assertEquals(2,AppSettings.effectiveModelChoice(13,2));
    }
    @Test public void gtPInfoParsing() {
        String lines = "info move A9 visits 90 winrate 0.75 scoreLead 4.1 order 0 pv A9 " +
            "info move J1 visits 6 winrate 0.42 scoreLead -3.3 order 1 pv J1 " +
            "rootInfo visits 100 winrate 0.68 scoreLead 3.1\nplay A9\n";
        KataGoClient.Result result = NativeGoAnalysisEngine.parseAnalysis(lines, 2);
        assertEquals(2, result.moves.size());
        assertEquals(0, result.moves.get(0).index);
        assertEquals(80, result.moves.get(1).index);
        assertEquals(0.68, result.winrate, 0.0001);
        assertEquals(100,result.rootVisits);
        assertTrue(result.withTiming(0,true).cached);
    }
}
