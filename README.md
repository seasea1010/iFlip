<p align="center">
  <img src="assets/iflip-logo.svg" alt="iFlip" width="96" height="96">
</p>

<h1 align="center">iFlip</h1>

<p align="center">
  nubia Flip 2 で iOS を動かすための、iDroid のフォーク。<br>
  A fork of <a href="https://github.com/tiann/iDroid">iDroid</a>, tuned for the nubia Flip 2.
</p>

---

iFlip は [tiann/iDroid](https://github.com/tiann/iDroid) のフォークです。本家は、未改変の
iOS ユーザースペースを arm64 Android の通常アプリの中でネイティブ実行します（root 不要、
フラッシュ不要、CPU エミュレーションなし。Apple の XNU カーネルの代わりを `ikernel` が務めます）。

iFlip の目的はひとつで、**nubia Flip 2（A404ZT / Dimensity 7300X / Mali-G615 MC2 /
RAM 6GB / 128GB / Android 16）で落ちずに使えること**です。本家の想定（iOS 用に約 6GB、
8GB 推奨、空き約 50GB）に対して Flip 2 は下限ちょうどなので、iFlip は「速さ」より
「落ちない・重くならない」を優先します。

## 本家からの変更点

- **名前・アイコン・パッケージ名を変更**（`dev.seasea.iflip`）。本家と共存インストール
  できますが、ファームウェア（約 50GB）は共有されません。128GB 機で両方入れると容量を
  圧迫するので注意してください。
- **ホーム画面を新設**。アプリを開くと必ず iFlip のホーム画面が開き、iOS は自動起動
  しません。起動はボタンから明示的に行います。Material You（ダイナミックカラー、
  ダーク／ライト追従）で作られています。
- **Flip 2 プロファイル**（安定／バランス／限界）。安定が既定で、60Hz・描画品質を
  下げめ・重い橋渡し機能オフ寄りにします。負荷が上がったら解像度→リフレッシュレート→
  橋渡し機能の順で軽い方へ逃げます。
- **クラッシュ表示**。前回異常終了していたら、次回起動時にホーム画面と詳細画面で
  全文を表示します（コピーボタン付き、外部送信なし）。
- Android アプリ部分を **Gradle + Material Components** でビルドします
  （`scripts/build-apk.sh` が入口、材料集めは従来どおり）。
- 表示リンクのソケット名など、本家と衝突しうる識別子を分離しました。

ゲスト側の識別子（`dev.idroid.*` のデーモン名や bundle ID 等）と内部識別子は、
ファームウェア準備と上流追従のため本家のまま残しています。

## 正直な制限（Flip 2）

- RAM 6GB は本家の「対応」下限で、Android 自体の分を引くと余裕はほぼありません。
  メモリ不足で Android に止められる可能性は残ります。メモリ拡張（仮想 RAM）が
  あれば有効化を推奨します。
- Mali-G615 は `dualSrcBlend` が無く、本家の既知問題（マルチタスク画面でアプリを
  消すと iOS が再起動することがある）が起きえます。MC2 構成は本家未確認です。
- 空き容量が約 50GB 必要です（IPSW を用意すれば約 39GB）。
- App Store の暗号化アプリは動きません。携帯電話回線は使えません。
- 「絶対に重くならない」とは約束しません。約束するのは、自作部分で重くしないことと、
  重くなる前に段階的に軽い設定へ逃げることです。

詳しくは [KNOWN-ISSUES.md](KNOWN-ISSUES.md)（本家の既知問題）を参照してください。

## ビルド

GitHub Actions の **APK** ワークフローが正です（guest 部分は Mac、アプリは
ubuntu + NDK 29 + JDK 21 + Gradle）。ローカルでは材料が揃った状態で
`scripts/build-apk.sh` を実行します。材料が欠けていると
`build-apk.sh: no ...` と警告し、Actions はそれを失敗として扱います。

## ライセンスと商標

GPL-3.0-or-later（[LICENSE](LICENSE)）。iFlip は iDroid の公式版ではなく、
iDroid の名前・アイコンは使っていません（[TRADEMARKS.md](TRADEMARKS.md)）。
Apple のファームウェアやバイナリは含みません。アプリが Apple のサーバーから
直接ダウンロードします。
