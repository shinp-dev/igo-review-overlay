package com.shinpstudio.igoreview;

/**
 * 9x9 / 13x13 analysis contract, independent of JNI or network transport.
 *
 * Values are always relative to the requested side to play. Implementations
 * MUST be serialized on a worker thread, never the Android main thread.
 * Do not produce fabricated values if the model is not initialized.
 */
interface GoAnalysisEngine extends AutoCloseable {
    @Override default void close() {}
    KataGoClient.Result analyze(BoardRecognizer.Position board, int sideToPlay) throws Exception;
    default KataGoClient.Result analyze(BoardRecognizer.Position board,int sideToPlay,int[] problem) throws Exception {
        if(problem!=null)throw new UnsupportedOperationException("詰碁モード非対応");
        return analyze(board,sideToPlay);
    }
}
