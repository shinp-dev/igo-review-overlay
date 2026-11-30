package com.shinpstudio.igoreview;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.Arrays;

public class LocalProblemTest {
    @Test public void isolatedProblemGetsAutomaticClippedBounds() {
        int[] stones=new int[169];
        Arrays.fill(stones,BoardRecognizer.EMPTY);
        BoardRecognizer.Position p=new BoardRecognizer.Position(stones,-1,BoardRecognizer.BLACK);
        assertNull(NativeGoAnalysisEngine.automaticProblem(p));
        stones[0]=BoardRecognizer.BLACK;
        stones[2*13+3]=BoardRecognizer.WHITE;
        assertArrayEquals(new int[]{0,0,5,4,-1},NativeGoAnalysisEngine.automaticProblem(p));
    }

    @Test public void autoProblemEvaluatesAllOriginalStoneLocations() {
        int[] stones=new int[169];
        Arrays.fill(stones,BoardRecognizer.EMPTY);
        stones[0]=BoardRecognizer.BLACK;
        stones[1]=BoardRecognizer.WHITE;
        BoardRecognizer.Position p=new BoardRecognizer.Position(stones,-1,BoardRecognizer.WHITE);
        String report=info("A12",100,0.8,0)+" rootInfo visits 100 winrate 0.5 scoreLead 0";
        KataGoClient.Result result=NativeGoAnalysisEngine.parseProblem(report,1,p,
            NativeGoAnalysisEngine.automaticProblem(p));
        assertEquals(0.4,result.moves.get(0).localScore,1e-9);
    }

    @Test public void rectangularMovesUseGtpCoordinatesAndPass() {
        assertEquals("A13,B13,A12,B12,pass",
            NativeGoAnalysisEngine.problemMoves(13,new int[]{0,0,1,1,0}));
        assertFalse(NativeGoAnalysisEngine.inProblem(2,13,new int[]{0,0,1,1,0}));
        assertEquals("J1",NativeGoAnalysisEngine.coordinate(80,9));
    }

    @Test public void targetChainIncludesConnectedStonesOnly() {
        int[] stones=new int[169];
        Arrays.fill(stones,BoardRecognizer.EMPTY);
        stones[0]=stones[1]=stones[13]=stones[15]=BoardRecognizer.BLACK;
        BoardRecognizer.Position p=new BoardRecognizer.Position(stones,-1,BoardRecognizer.WHITE);
        assertEquals(Arrays.asList(0,1,13),NativeGoAnalysisEngine.targetGroup(p,0));
    }

    private static String info(String move,int visits,double ownership,int order){
        StringBuilder s=new StringBuilder("info move "+move+" visits "+visits+" winrate 0.5 scoreLead 0 order "+order+" pv "+move+" B12 movesOwnership");
        for(int i=0;i<169;i++)s.append(" ").append(i==0?ownership:0.0);
        return s.toString();
    }

    @Test public void localOwnershipRanksMovesAndFiltersOutside() {
        int[] stones=new int[169];
        Arrays.fill(stones,BoardRecognizer.EMPTY);
        stones[0]=BoardRecognizer.BLACK;
        BoardRecognizer.Position p=new BoardRecognizer.Position(stones,-1,BoardRecognizer.WHITE);
        String report=info("B13",100,0.1,0)+" "+info("A12",80,0.9,1)+" "+info("C13",200,1.0,2)
            +" rootInfo visits 380 winrate 0.5 scoreLead 0";
        KataGoClient.Result result=NativeGoAnalysisEngine.parseProblem(report,3,p,new int[]{0,0,1,1,0});
        assertEquals(2,result.moves.size());
        assertEquals(13,result.moves.get(0).index);
        assertEquals(0.9,result.moves.get(0).localScore,1e-9);
        assertEquals("A12 B12",result.moves.get(0).pv);
    }
}
