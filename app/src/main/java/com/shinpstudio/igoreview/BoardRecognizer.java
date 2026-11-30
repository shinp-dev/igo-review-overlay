package com.shinpstudio.igoreview;
import android.graphics.Rect;
import android.media.Image;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** 9x9 / 13x13 board detector. Frame edges MUST align with the four outermost intersections. */
final class BoardRecognizer {
    static final int EMPTY=0,BLACK=1,WHITE=2,UNKNOWN=3;
    // Sample around the stone beyond the last-move ring and away from the grid
    // lines, including the calibration outline drawn on the outermost lines.
    private static final int[][] OFFSETS = {
        {30,13}, {30,-13}, {-30,13}, {-30,-13},
        {13,30}, {13,-30}, {-13,30}, {-13,-30}
    };
    // The joseki caption can overlap the lower half of the last row.
    // Sample the upper annulus instead of the inner core: the last-move
    // ring and our own candidate markers occupy the core, and a small
    // calibration error can move core samples onto the ring.
    private static final int[][] BOTTOM_OFFSETS = {
        {30,-12}, {-30,-12}, {25,-20}, {-25,-20},
        {17,-28}, {-17,-28}, {10,-32}, {-10,-32}
    };
    static final class RecognitionException extends IllegalArgumentException {
        final String detail;

        RecognitionException(String message, String detail) {
            super(message);
            this.detail = detail;
        }
    }
    static final class Position {
        final int[] stones;
        final int last,turn,size;
        Position(int[] stones,int last,int turn){this.size=stones.length==81?9:stones.length==169?13:0;if(size==0)throw new IllegalArgumentException("Unsupported board size");this.stones=stones;this.last=last;this.turn=turn;}
        boolean sameStones(Position p){return p!=null&&Arrays.equals(stones,p.stones);}
        boolean same(Position p){return sameStones(p)&&turn==p.turn;}
    }
    static Position read(Image image,Rect frame){
        return read(image,frame,9);
    }
    static Position read(Image image,Rect frame,int size){
        Image.Plane plane=image.getPlanes()[0];
        return read(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(),
            image.getWidth(), image.getHeight(), frame.left, frame.top, frame.right, frame.bottom,size);
    }
    static Position read(ByteBuffer data, int stride, int pixelStride, int width, int height,
            int left, int top, int right, int bottom) {
        return read(data,stride,pixelStride,width,height,left,top,right,bottom,9);
    }
    static Position read(ByteBuffer data, int stride, int pixelStride, int width, int height,
            int left, int top, int right, int bottom,int size) {
        if(size!=9&&size!=13)throw new IllegalArgumentException("Unsupported board size");
        int boardWidth = right - left, boardHeight = bottom - top;
        float stepX = boardWidth / (float)(size-1), stepY = boardHeight / (float)(size-1);
        int marginX = Math.round(stepX * .30f), marginY = Math.round(stepY * .30f);
        if (boardWidth < 240 || boardHeight < 240 || Math.abs(boardWidth - boardHeight) > boardWidth * .07f
                || left < marginX || top < marginY || right + marginX >= width || bottom + marginY >= height) {
            throw new RecognitionException("盤面枠を"+size+"路の外周交点に合わせてください",
                "frame does not fit the image with sampling margins " + marginX + "x" + marginY);
        }
        int[] board=new int[size*size];int markers=0,markedIndex=-1,markedColor=UNKNOWN,count=0;
        for(int row=0;row<size;row++) for(int col=0;col<size;col++){
            int cx=Math.round(left+stepX*col),cy=Math.round(top+stepY*row);
            int[] votes=new int[4];
            boolean bottomRow = row == size - 1;
            for(int[] delta:bottomRow ? BOTTOM_OFFSETS : OFFSETS) votes[classify(pixel(data,stride,pixelStride,
                cx+Math.round(stepX*delta[0]/100f),cy+Math.round(stepY*delta[1]/100f)))]++;
            int color=votes[BLACK]>=6?BLACK:votes[WHITE]>=6?WHITE:votes[EMPTY]>=6?EMPTY:UNKNOWN;
            if (color == UNKNOWN) {
                throw new RecognitionException("盤面認識失敗（"+size+"路・"+(col+1)+"列 "+(row+1)+"行）",
                    "column=" + (col + 1) + ", row=" + (row + 1) + ", votes(empty/black/white/unknown)="
                        + Arrays.toString(votes));
            }
            board[row*size+col]=color;
            if(color!=EMPTY){
                count++;
                if(marked(data,stride,pixelStride,cx,cy,Math.min(stepX,stepY),color,bottomRow)){
                    markers++;markedIndex=row*size+col;markedColor=color;
                }
            }
        }
        int turn=markers==1?(markedColor==BLACK?WHITE:BLACK):(count==0?BLACK:UNKNOWN);
        return new Position(board,markers==1?markedIndex:-1,turn);
    }
    static int inferTurn(Position previous,Position current){
        if(current.turn!=UNKNOWN)return current.turn;
        if(previous==null||previous.size!=current.size)return UNKNOWN;
        if(current.sameStones(previous))return previous.turn;
        int newBlack=0,newWhite=0;
        for(int i=0;i<current.stones.length;i++){
            if(previous.stones[i]==EMPTY&&current.stones[i]==BLACK)newBlack++;
            if(previous.stones[i]==EMPTY&&current.stones[i]==WHITE)newWhite++;
        }
        if(newBlack==1&&newWhite==0)return WHITE;
        if(newWhite==1&&newBlack==0)return BLACK;
        return UNKNOWN;
    }
    private static boolean marked(ByteBuffer data,int stride,int ps,int cx,int cy,float size,int color,boolean bottomRow){
        int opposite=0;
        // Ignore the lower half of the marker too; caption glyphs can mimic it.
        for(int i=bottomRow?9:0;i<16;i++){
            double angle=Math.PI*2*i/16;
            int x=cx+Math.round((float)Math.cos(angle)*size*.24f);
            int y=cy+Math.round((float)Math.sin(angle)*size*.24f);
            int v=pixel(data,stride,ps,x,y);
            int r=(v>>16)&255,g=(v>>8)&255,b=v&255;
            if((color==WHITE&&Math.max(r,Math.max(g,b))<110)
                ||(color==BLACK&&Math.min(r,Math.min(g,b))>165))opposite++;
        }
        return opposite >= (bottomRow ? 5 : 8);
    }
    private static int classify(int rgb){
        int r=(rgb>>16)&255,g=(rgb>>8)&255,b=rgb&255;
        int min=Math.min(r,Math.min(g,b)),max=Math.max(r,Math.max(g,b));
        // Wood grain is sometimes bright enough to resemble white stones.
        if(r>145&&r-b>34&&r-g>8)return EMPTY;
        if(max<125&&max-min<70)return BLACK;
        if(min>160&&max-min<56)return WHITE;
        return UNKNOWN;
    }
    private static int pixel(ByteBuffer data,int stride,int ps,int x,int y){
        int k=y*stride+x*ps;
        return ((data.get(k)&255)<<16)|((data.get(k+1)&255)<<8)|(data.get(k+2)&255);
    }
}
