# 9路向け端末内エンジン

## 現時点
`NativeGoAnalysisEngine` を通常モードで使用。KataGo v1.17.2のEigen CPUバックエンドをNDKでarm64向けクロスコンパイルし、モデルg170 b6c96を同梱する。既存の `LanGoAnalysisEngine` は旧PC連携方式としてのみ保管。

**モデルの軽量化とエンジン組み込みは別問題。**
初版はg170 b6c96を使ってGTPとスクリーンキャプチャを結ぶ。今回、公式9路専用 `kata9x9-b18c384nbt-20231025` もAPKに同梱し、設定画面で切り替えられるようにした（標準はg170）。9路専用の強さと端末内速度は未測定。精度だけでなく初期ロード時間・探索量・消費電力で評価する。探索スレッドは通常2、高負荷4、最大負荷6から選択し、GTP起動時に適用する。

## 検証目標
1. GitHub Actionsでarm64ネイティブ実行ファイルのビルドとモデルのSHA-256検証が成功する
2. APKに本体とネットワークが確実に同梱されている
3. Pixel 8aで `boardsize 9`、`loadsgf`、`kata-search_analyze` が正常動作する
4. 9路序盤・接触戦・コウ・終盤を少なくとも数十局面検査する
5. 画面を切り替え続けても古い候補が残らず、終了時にネイティブプロセスが残らない
6. 回線を切った状態で解析できること

## 実装上の注意
- GTPでは局面をSGFのAB/AWとPLから復元。履歴を持たないためコウの禁着検証は限定的
- `kata-search_analyze` 出力の `info move` を解析する。rootInfo true を指定して探索ルートの勝率・目数差を取得
- `ProcessBuilder` はAPKの `nativeLibraryDir/libkatago.so` を直接実行。これはJNIライブラリではなく名前を.soにしたPIE実行ファイル
- Android 14以降のバイナリ実行制限、16KBページ対応、長時間連続解析について実機で確認する

## Git完全同梱構成

- `app/src/main/jniLibs/arm64-v8a/libkatago.so` : ARM64 PIE実行ファイル
- `third_party/KataGo`, `third_party/Eigen` : 固定リビジョン対応ソースとライセンス
- `third_party/KataGo-models` : 両公式モデルの32MiB以下の分割ファイル（通常Git）
- `third_party/KataGo.arm64.sha256` : バイナリの検証用SHA-256

通常Gradleは同梱ファイルだけを検証し、モデルの元のgzipバイト列を復元してAPKに格納する。ネットワーク取得、NDK/CMakeは不要。モデル取り込み機能は従来通り。欠落・破損時にはビルド失敗とし、取得し直さない。

### 明示的なエンジン再ビルド（通常は不要）

同梱ソースとNDK 27.3.13750724 / CMake 3.22.1 / Ninjaを用いる。
`cmake -S third_party/KataGo/cpp -B .native-build/rebuild -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE=<NDK>/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-34 -DANDROID_STL=c++_static "-DCMAKE_CXX_FLAGS=-DBYTE_ORDER=1234 -DLITTLE_ENDIAN=1234 -DBIG_ENDIAN=4321" -DUSE_BACKEND=EIGEN -DEIGEN3_INCLUDE_DIRS=<absolute path>/third_party/Eigen -DNO_GIT_REVISION=1 -DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384`
次に `cmake --build .native-build/rebuild --target katago --parallel 2`。
生成されたkatagoをlibkatago.soに格納し、SHA-256を更新する。通常のビルドやCIからはこの処理を実行しない。

### 外部取得の禁止

初回同梱専用Actionsと取得・移行用スクリプトは撤去済み。通常CIはGit管理済みのソース・実行ファイル・モデルのみを利用し、エンジンやモデルの外部取得を行わない。欠落や不整合時はビルドを中止する。

## 探索方針・性能計測とOpenCL試験版

- 探索方針は標準 (1.0/0.10/0.30)、バランス (0.75/0.20/0.40)、目数重視 (0.50/0.30/0.50) の順に winLoss/staticScore/dynamicScore の重みを変更する。後二者は棋力未検証。
- 結果キャッシュは同一盤面・手番・モデルハッシュ・バックエンド・スレッド・探索方針・訪問数・候補数で分離し、指定訪問数に達した解析のみ最大128局面保存。SGFスナップショット方式のため実棋譜のコウ履歴を復元していない。探索ツリー引き継ぎは未実装。
- 状態表示とlogcat (NativeKataGo) に実訪問数・探索秒数・訪問数/秒を表示。maxTime=20の上限は維持。
- GPUバックエンドは任意の検証済みARM64 PIE `app/src/main/jniLibs/arm64-v8a/libkatago_opencl.so` と `third_party/KataGo.opencl.arm64.sha256` がGitに同梱されたビルドでのみ選択可能。現時点ではバイナリ未同梱。CPU版は従来通り動作する。
- GPU試作には同梱KataGoのUSE_BACKEND=OPENCLビルド、OpenCLヘッダーとAndroidでロード可能なICD/ドライバの確認が必要。Pixel 8a実機でドライバ可視性、チューニング、同一モデル・局面の数値と速度を確認後にバイナリを追加する。通常ビルドで外部取得しない。


## GPU試験ビルド（Windows・明示実行）

通常のGradleビルドはCPU同梱版のまま動作する。GPU用ファイルが揃った場合だけ、設定にOpenCLまたはVulkan/clvkが出る。バイナリの存在は実機での動作を保証しない。

- NDK 27.3.13750724、CMake 3.22.1、Git、Android SDK platform-toolsが必要。
- 端末のドライバをリンク時だけ参照するOpenCL版：
  `powershell -NoProfile -ExecutionPolicy Bypass -File build-gpu.ps1 -Backend OpenCL -Serial <adb serial>`
- clvk版は、公式clvkソースから別途ビルドしたARM64のオンラインコンパイラ込み libOpenCL.so（SONAME libOpenCL.so、静的C++ランタイム）とそのライセンス・依存ライブラリの告知ファイルが必要：
  `powershell -NoProfile -ExecutionPolicy Bypass -File build-gpu.ps1 -Backend clvk -ClvkLibrary <path> -ClvkLicense <notices>`
- 初回の明示GPUビルドのみ、Khronos OpenCL-Headersのv2024.10.24を取得する。取得済みのヘッダは -OpenCLHeaders で指定可能。通常のGradleでは取得しない。
- スクリプトはGPU実行ファイルとSHA-256を生成し、clvkの場合はライブラリと告知も同梱する。ベンダードライバはAPKに含めない。
- OpenCLとclvkは別の実行ファイル、設定ID、解析キャッシュキー、チューニング用HOMEを使う。初回起動時にアプリ側からドライバをロードできるか、探索が完了するかを実機確認すること。clvkの推移的依存ライブラリは事前に確認すること。
- GPU用バイナリはまだGitにコミットしていない。クロスビルド、APKビルド、Pixel 8aでの実行はいずれも未検証。
