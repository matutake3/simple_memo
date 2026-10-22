# Play Console 作業指示（シンプルメモ帳＆ToDo / アップデート 1.0.6）

公開済みアプリのアップデートです。

- アプリ名: シンプルメモ帳＆ToDo 色分け・チェックリスト
- パッケージ名: `jp.simplist.memo`
- 今回のバージョン: versionCode `8` / versionName `1.0.6`
- 目的: Play Console のポリシー問題 2 件の解消
  1. 「Android 16（API レベル 36）以降を対象とする必要があります」→ compileSdk / targetSdk を 35 から 36 に更新
  2. 「Google Play Billing Library 8.0.0 以降を使用する必要があります」→ 公開中の 1.0.5 は旧 Billing。コードは既に 9.1.0 に移行済みなので、この版を出せば解消
- 新規権限なし。掲載情報・申告の変更なし。

## ビルド済みファイル

```
F:\ShareFolders\Project\morphyca-workspace\morphyca-app\release-drops\2026-10-20-memo-target36\simple-memo-1.0.6-vc8.aab
```

## リリースノート（ja-JP）

```
・最新の Android に対応しました。
・不具合を修正しました。
```

## 手順

1. 製品版 → 新しいリリースを作成 → 上の AAB をアップロード
2. リリース名 `8 (1.0.6)`、リリースノートは上の 2 行
3. 次へ → 保存 → 公開の概要 → 審査に送信
