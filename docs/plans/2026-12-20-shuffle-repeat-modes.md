# AKRemote の shuffle / repeat を正しく切り替え、現在のモードを status に出す

要件の出典: GitHub issue #31 (設計は決定済み。この計画は再設計しない)。ブランチ `fix/shuffle-repeat-modes`
(`origin/main` 886fcca ベース。PR 先は main)。実機は使えないので、検証はすべて `verify/run_all.sh` で行う。

## Open questions

なし。判断が分かれうる点は既定を決めて Design notes に書いた (`value` の小数は切り捨て、範囲外は
`value_out_of_range`、post-control refresh の遅延 1 秒)。

## Preconditions (オーケストレーター)

- この worktree には `tools/android-sdk` が無い (`.gitignore` 対象)。無いと `verify/run_all.sh` が
  `missing tool` で失敗する。最初の委譲の前にシンボリックリンクを作る:
  `ln -s /home/server/github/akscrobble/tools/android-sdk /home/server/orca/workspaces/akscrobble/marlin/tools/android-sdk`
- 共通の検証コマンド: `bash verify/run_all.sh` (リポジトリルートで実行する。スクリプトは自分で `cd` する)。
  最後に `ALL VERIFY PASS` が出れば成功。

## Goal

- `POST /api/control` の `{"action":"shuffle"}` / `{"action":"repeat"}` が、毎回 0 を設定するのをやめて
  実際にモードを巡回させる。
  - repeat: 0(off) → 2(all) → 1(one) → 0
  - shuffle: 0 → 1 → 0
- 任意の `"value"` で値を直接指定できるようにする (shuffle は 0..1、repeat は 0..2)。
- `GET /api/status` と SSE の status に、`"shuffleMode": 0|1|null` と `"repeatMode": 0|1|2|null` を加える。
  モードが不明なとき、またはプレイヤーが AKMusic でないときは null にする。

## Non-goals

- akremote リポジトリの `docs/api.md` の更新。別リポジトリなので、フォローアップとして扱う。
  このリポジトリには /api/control と /api/status の API 文書が無く、埋め込み Web UI も無い。
  `RemoteActivity` は shuffle/repeat を使っていない。
- ScrobbleService、PlayTracker、RemoteActivity、UI 文字列の変更。
- AKMusic 以外のプレイヤーでの shuffle/repeat (従来どおり 409 `unsupported_by_player`)。
- 定期ポーリング用のタイマー。

## Design notes

**AKMusic の実際の挙動** (`~/akremote-apk/AkMusic-jadx/sources/com/iriver/ak/music/player/service/MediaPlaybackService.java` L419-440 と L444-490)
- `onCustomAction("CUSTOM_ACTION_PLAY_REPEAT_MODE", b)` は `setRepeatMode(b.getInt("CUSTOM_ACTION_PLAY_EXTRA_REPEAT", 0))` を呼ぶ。
- `onCustomAction("CUSTOM_ACTION_PLAY_SUFFLE_MODE", b)` は `setShuffleMode(b.getInt("CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE", 0))` を呼ぶ。
- どちらもトグルではない。現状は extras=null で送っているので、押すたびに 0 になる。これがバグの原因。
- `onCommand("CUSTOM_COMMAND_ACTION_PREPARE", _, rr)` は `rr.send(0, bundle)` で応答する。bundle のキー:
  - `CUSTOM_ACTION_PLAY_EXTRA_REPEAT` (int)
  - `CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE` (int)
  - `CUSTOM_ACTION_PLAY_REMOTE_CONTROLLER` (bool)
- `MediaPlaybackManagerImpl` が null のときは応答しない。だから応答が来ないことを前提に、必ずタイムアウトを持つ。
- **PREPARE には副作用がある。** 応答の前に `setPlaybackStateCompact(0)` を呼ぶ。その結果:
  - PlaybackState が再発行される。PlayerLink の `onPlaybackStateChanged` → `ScrobbleService.onState`
    → `RemoteServer.notifyChanged()` → status の再構築、という echo が起きる。
  - AKMusic の FF/REW スキャン状態 (`mScanMode`) も解除される。
  - したがってクエリは必要最小限にする。設計上の制約は 3 つ:
    - `buildStatusJson` は非同期にリフレッシュを予約するだけで、待たない。
    - 「不明または古い」ことを理由にした lazy クエリは、前回のクエリ開始から `MODE_STALE_MS` (3000ms) 以上経ったときだけ出す。
    - echo で起きる再構築は、直前にクエリしたばかりなので新しいクエリを出さない。これで自己持続ループを防ぐ。

**スレッドモデル**
- `doControl` は HTTP の `akremote-worker` プールスレッドで動く。main スレッドでは決して動かないので、
  ここで最大 500ms 待ってよい。
- ResultReceiver は `new ResultReceiver(null)` で作る。Handler が null なので、`onReceiveResult` は
  binder スレッドで直接呼ばれる。
- `notifyChanged()` の pusher スレッドと、`watchdog` (ScheduledThreadPoolExecutor) のスレッドもキャッシュに触る。

**ロック**
- キャッシュの状態はすべて新しい `modeLock` で守る。
- `modeLock` を握ったまま、次のことをしてはいけない:
  - PlayerLink の呼び出し (binder IPC)
  - `notifyChanged()` / `broadcastStatus()`
  - `sseLock` / `formatLock` / `openSockets` の取得
  - `watchdog.schedule`
- 待機は `modeLock.wait(ms)` で行う。wait はロックを解放するので、binder スレッドのコールバックが `modeLock` を取れる。
- toggle を直列化するために `modeControlLock` を置く。これが無いと、連打したときに両方が 0 を読み、両方が 1 を送ってしまう。
  - 順序は常に `modeControlLock` → `modeLock`。
  - コールバックとバックグラウンド処理は `modeControlLock` を取らないので、デッドロックしない。

**古い応答を捨てる規則**
- PlayerLink に `generation()` を足す。これは接続ごとに変わる番号で、onConnected と cleanup で増える。
- RemoteServer は `commandStamp` を持つ。コマンドの送信に成功するたび、またはリンクがリセットされるたびに増える。
- 各クエリは発行時の generation と stamp を記録する。
- 応答は次の 3 つを満たすときだけ採用する (純粋関数 `RemoteRules.acceptModeReply` にして単体テストする):
  - 発行時の generation が現在の generation と等しい。
  - 発行時の stamp が現在の stamp と等しい。
  - クエリ id が現在の in-flight id と等しい。
- これで、前のセッションへの応答や、コマンドより前に出したクエリへの応答が、新しい状態を上書きしなくなる。

**in-flight とスロットル**
- in-flight のクエリは同時に 1 つまで。
- バックグラウンドのクエリは、開始の間隔を `MODE_MIN_INTERVAL_MS` (1000ms) 以上空ける。
  間隔が足りない、または in-flight があるときは、`refreshPending` を立てて後で 1 回だけ実行する。
  - 実行のきっかけは、`watchdog` による遅延実行、応答の受信、タイムアウトのいずれか。
  - だからコントロール後のリフレッシュが恒久的に落ちることはない。
- in-flight は `MODE_QUERY_TIMEOUT_MS` (1500ms) で強制的に解除する (watchdog のタスクと、次のリクエスト時の期限チェックの両方で)。
  応答が失われても、in-flight のまま固まらない。

**コントロールの流れ**
- 明示的な `value` があれば、それを extras に入れて送るだけ。
- `value` が無い場合は、現在のモードを次の手順で得てから、次の巡回値を送る:
  1. 新しい PREPARE を発行する。このときは 1 秒間隔のスロットルを無視してよいが、in-flight が 1 つまでという制約は守る。
     既に in-flight があれば、その応答を待つ。
  2. 最大 `MODE_WAIT_MS` (500ms)、応答による `modesVersion` の更新を待つ。
  3. 更新が無ければ、`MODE_STALE_MS` 以内のキャッシュを使う。
  4. それでも不明なら 503 `player_unavailable` を返す。推測はしない。
- 送信に成功したら、次のことをする:
  1. 送った値をキャッシュに書く。`commandStamp++` で、in-flight のクエリの応答を無効にする。
  2. `notifyChanged()` を呼ぶ。
  3. `MODE_POST_CONTROL_DELAY_MS` (1000ms) 後に PREPARE を予約する。遅らせる理由: custom action と command の到着順は
     保証されない。即座に PREPARE を出すと、モード変更前の値が返り、それが新しい stamp のもとで採用されてしまう。
- 同じ理由で、最後のコマンドから 1000ms 以内は、どの経路の PREPARE も遅延させる。この間の連打は、直前に送った値を
  キャッシュから読んで巡回する。

**変化の検出**
- RemoteServer が受け取るイベントは `notifyChanged()` だけで、`broadcastStatus()` は SSE クライアントがいないと何もしない。
  そこで、`notifyChanged` が pusher に投げる Runnable の先頭で `pollModeTriggers()` を呼ぶ。
  - この Runnable は SSE クライアントの有無に関係なく走る。
  - (link, generation, mediaId) が変わったら、リフレッシュを要求する。これで「リンクの接続時」と「メタデータの変化時」を拾う。
- ScrobbleService は変更しない。

**`value` の検証**
- `parse()` の既存パターンに揃える:
  - `"value"` キーがあって有限の数でない (null を含む) → `invalid_value`
  - 範囲外 → `value_out_of_range` (setVolume と同じエラーコード)
  - 小数は既存の `finiteLong` と同じく切り捨てる (1.5 → 1)。

**却下した案**
- ScrobbleService に明示的なフックを足す案: 変更範囲が広がるので採らない。
- 定期ポーリング: PREPARE の副作用でスキャンが解除されるので採らない。
- 応答を `broadcastStatus()` で直接配信する案: binder スレッドで status を構築したくないので採らない。
  代わりに、合流される非同期の `notifyChanged()` を使う。
- モードを推測して巡回させる案: 仕様で禁止されている。

**コードスタイル**
- `-source 8` でビルドするが、既存コードはすべて無名クラスで書かれているので、ラムダは使わない。
- core (`scrobbler/src/com/akscrobble/core/`) に `android.` を書かない (`verify/test_scrobbler_purity.py`)。
- テストは `com.akscrobble.core.*` だけを import する。

### Task 1: RemoteRules に定数・検証・巡回・応答採用規則と value 付き parse を加え、PlayerLink に sendCommand と generation を加える

- Files to touch:
  - `scrobbler/src/com/akscrobble/core/RemoteRules.java`
  - `scrobbler/test/RemoteRulesTests.java`
  - `scrobbler/src/com/akscrobble/PlayerLink.java`
- Files NOT to touch: `scrobbler/src/com/akscrobble/RemoteServer.java`, `scrobbler/src/com/akscrobble/ScrobbleService.java`, `scrobbler/test/ScrobblerTests.java`, `verify/**`, `build/**`, `docs/**`
- New dependencies: none
- Steps:
  1. `RemoteRules.java` に、既存の定数の下に次を追加する。綴りは AKMusic の実物どおり:
     ```java
     public static final String COMMAND_PREPARE = "CUSTOM_COMMAND_ACTION_PREPARE";
     public static final String EXTRA_REPEAT = "CUSTOM_ACTION_PLAY_EXTRA_REPEAT";
     public static final String EXTRA_SHUFFLE = "CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE";
     public static final String EXTRA_REMOTE_CONTROLLER = "CUSTOM_ACTION_PLAY_REMOTE_CONTROLLER";
     public static final int SHUFFLE_OFF = 0, SHUFFLE_ON = 1;
     public static final int REPEAT_OFF = 0, REPEAT_ONE = 1, REPEAT_ALL = 2;
     ```
  2. `Command` に `public final Integer mode;` を追加する。値は、shuffle/repeat で `"value"` が指定されたときだけ非 null で、それ以外は常に null。
     - private コンストラクタに引数 `Integer mode` を最後に加える。
     - 既存の `new Command(...)` 呼び出し (`fail()` を含む) をすべて更新し、`mode` に null を渡す。
     - shuffle/repeat の `value` フィールドは 0L のままにする。
  3. `parse()` の分岐を変える。`play`/`pause`/`next`/`prev` は今と同じ。`shuffle`/`repeat` は次のように処理する:
     - `request.containsKey("value")` が false → `new Command(null, action, 0L, null, null, null)`
     - true → `Long v = finiteLong(request.get("value"))`
       - `v == null` → `fail("invalid_value")`
       - shuffle で `!validShuffle(v)`、または repeat で `!validRepeat(v)` → `fail("value_out_of_range")`
       - それ以外 → `mode = Integer.valueOf(v.intValue())` を入れた Command
  4. 純粋なヘルパーを public static で追加する:
     - `boolean validShuffle(long v)` — v が 0 または 1 のとき true
     - `boolean validRepeat(long v)` — v が 0..2 のとき true
     - `int nextShuffle(int current)` — 0→1、1→0。範囲外なら `IllegalArgumentException`
     - `int nextRepeat(int current)` — 0→2、2→1、1→0。範囲外なら `IllegalArgumentException`
     - `boolean acceptModeReply(long queryId, long inFlightId, int issuedGeneration, int currentGeneration, long issuedStamp, long currentStamp)`
       — `queryId != 0 && queryId == inFlightId && issuedGeneration == currentGeneration && issuedStamp == currentStamp` のとき true
     - `long throttleDelay(long lastStartElapsed, long nowElapsed, long minIntervalMs)`
       — `lastStartElapsed < 0` (一度も開始していない) なら 0。それ以外は `max(0, lastStartElapsed + minIntervalMs - nowElapsed)`
     - `boolean isStale(long atElapsed, long nowElapsed, long maxAgeMs)`
       — `atElapsed < 0` なら true。それ以外は `nowElapsed - atElapsed > maxAgeMs`
     - 各メソッドに 1 行の javadoc を付ける。`acceptModeReply` には「古いセッションへの応答や、コマンドより前に出したクエリへの応答を捨てる」と書く。
  5. `RemoteRulesTests.run()` に、既存の `TestKit.eq` / `TestKit.check` スタイルでケースを追加する。最低限:
     - 定数 4 つの文字列値
     - `parse("action","shuffle").mode == null`
     - `parse("action","repeat","value",Long.valueOf(2L)).mode == 2`
     - `parse("action","shuffle","value",Long.valueOf(1L)).mode == 1`
     - repeat の value 3 → `value_out_of_range`
     - shuffle の value -1 → `value_out_of_range`
     - shuffle の value `Double.NaN` → `invalid_value`
     - repeat の value に null を put → `invalid_value`
     - repeat の value "1" (String) → `invalid_value`
     - `nextRepeat`: 0→2、2→1、1→0。`nextShuffle`: 0→1、1→0
     - `nextRepeat(3)` が `IllegalArgumentException` を投げること (try/catch して `TestKit.check`)
     - `acceptModeReply`: 全一致 → true。generation 違い・stamp 違い・id 違い・id 0 → それぞれ false
     - `throttleDelay(-1, 5000, 1000) == 0`、`throttleDelay(4500, 5000, 1000) == 500`、`throttleDelay(3000, 5000, 1000) == 0`
     - `isStale(-1, 10, 3000)` が true、`isStale(1000, 4000, 3000)` が false、`isStale(1000, 4001, 3000)` が true
     - 既存のテストは消さない。`seek` の既存テストが `mode` 追加後も通ること。
  6. `PlayerLink.java` を変更する:
     - `import android.os.ResultReceiver;` を追加する。
     - `private volatile int generation;` を追加する。onConnected 内で `controller` を代入して `registerCallback` した直後に `generation++` する。
       `cleanup()` で controller を null にするときにも `generation++` する。どちらも main スレッドだけで書く。
     - `public int generation() { return generation; }` を追加する。javadoc は「接続ごとに変わる番号。古いセッションへの応答の判定に使う」。
     - `public boolean sendCommand(String command, Bundle args, ResultReceiver receiver)` を追加する。動作は既存の `sendCustomAction` と同じ形にする:
       - `MediaController current = controller;` が null なら false を返す。
       - `current.sendCommand(command, args, receiver)` を呼ぶ。Throwable は false。成功時は true。
       - TransportControls ではなく、ラップしている `MediaController` を使う (TransportControls には sendCommand が無い)。
     - 既存の挙動は変えない。
- Acceptance:
  - `RemoteRules` に上記の定数とメソッドがあり、`Command.mode` が存在する。
  - `{"action":"shuffle"}` の mode は null で、value 付きの検証は上記のとおり。
  - `PlayerLink.sendCommand` と `PlayerLink.generation()` がコンパイルされる。
  - RemoteServer は未変更のまま (この時点では shuffle/repeat の挙動は変わらない)。
  - core に `android.` が無い。
  - `bash verify/run_all.sh` が `ALL VERIFY PASS` で終わる。
- Verify: `bash verify/run_all.sh`

### Task 2: RemoteServer にモードのキャッシュとリフレッシュを実装し、status にモードを出し、shuffle/repeat を value 付きで送る

- Files to touch: `scrobbler/src/com/akscrobble/RemoteServer.java`
- Files NOT to touch: `scrobbler/src/com/akscrobble/core/**`, `scrobbler/src/com/akscrobble/PlayerLink.java`, `scrobbler/src/com/akscrobble/ScrobbleService.java`, `scrobbler/test/**`, `verify/**`, `build/**`, `docs/**`
- New dependencies: none
- 前提: Task 1 で追加された API を使う。`RemoteRules.{COMMAND_PREPARE, EXTRA_REPEAT, EXTRA_SHUFFLE, validShuffle, validRepeat, nextShuffle, nextRepeat, acceptModeReply, throttleDelay, isStale}`、`Command.mode`、`PlayerLink.sendCommand(String, Bundle, ResultReceiver)`、`PlayerLink.generation()`。
- Steps:
  1. `import android.os.ResultReceiver;` を追加する。定数を追加する:
     ```java
     private static final long MODE_STALE_MS = 3000L;
     private static final long MODE_MIN_INTERVAL_MS = 1000L;
     private static final long MODE_QUERY_TIMEOUT_MS = 1500L;
     private static final long MODE_WAIT_MS = 500L;
     private static final long MODE_POST_CONTROL_DELAY_MS = 1000L;
     ```
  2. フィールドを追加する。次の 2 つは final にする:
     - `private final Object modeLock = new Object();`
     - `private final Object modeControlLock = new Object();`

     次のフィールドはすべて「Guarded by modeLock」とコメントする:
     - `PlayerLink modeLink`
     - `int modeGeneration = -1`
     - `int shuffleMode = -1`, `int repeatMode = -1` (-1 は不明)
     - `long modesAtElapsed = -1L`
     - `long modesVersion`
     - `long commandStamp`
     - `long queryCounter`
     - `long inFlightId` (0 は in-flight なし)
     - `long inFlightStartedElapsed`
     - `long lastQueryElapsed = -1L`
     - `long lastCommandElapsed = -1L` (最後にコマンドの送信に成功した時刻)
     - `boolean refreshPending`
     - `boolean deferredScheduled`
     - `long seenMediaId = Long.MIN_VALUE`
  3. `private boolean syncModeLinkLocked(PlayerLink link)` を実装する。`modeLock` を握った状態で呼ぶ。
     - `link != modeLink || link.generation() != modeGeneration` なら、次のようにリセットして true を返す:
       - `modeLink = link`、`modeGeneration = link.generation()`
       - `shuffleMode = repeatMode = -1`、`modesAtElapsed = -1L`
       - `commandStamp++`、`modesVersion++`
       - `inFlightId = 0`、`refreshPending = false`、`seenMediaId = Long.MIN_VALUE`
       - `lastQueryElapsed` は維持する。
     - それ以外は false を返す。
     - `generation()` は volatile の読み取りだけなので、ロック中に呼んでよい。PlayerLink の他のメソッドはロック中に呼ばない。
  4. `private void requestModeRefresh(PlayerLink link, boolean bypassInterval, long minDelayMs)` を実装する。非ブロッキング。
     **`syncModeLinkLocked` と `requestModeRefresh` は、AKMusic の接続中リンクに対してだけ呼ぶ。** PlayerLink にはパッケージ名の getter が無いので、呼び出し側が確認する。
     確認しているのは `controlMode` (`akMusicOnly` の確認の後)、`pollModeTriggers`、`runPendingModeRefresh`、`appendModesJson`。
     1. `modeLock` の中で、次の順に判定する:
        - `syncModeLinkLocked(link)` を呼ぶ。
        - in-flight の期限が切れていれば (`inFlightId != 0` かつ `now - inFlightStartedElapsed >= MODE_QUERY_TIMEOUT_MS`)、`inFlightId = 0` にする。
        - `inFlightId != 0` なら、`refreshPending = true` にして return する。
        - `delay` を次の 3 つの最大値として計算する。3 つ目は bypassInterval でも必ず適用する:
          - `minDelayMs`
          - `bypassInterval ? 0 : RemoteRules.throttleDelay(lastQueryElapsed, now, MODE_MIN_INTERVAL_MS)`
          - `RemoteRules.throttleDelay(lastCommandElapsed, now, MODE_POST_CONTROL_DELAY_MS)`

          3 つ目は、コマンド直後の PREPARE が変更前の値を返し、それが新しい stamp のもとで採用されるのを防ぐ。
        - `delay > 0` なら、`refreshPending = true` にし、`deferredScheduled` が false のときだけ true にして「予約する」と記録してから抜ける。
        - それ以外 (`delay == 0`) なら、クエリを開始する:
          - `id = ++queryCounter`、`inFlightId = id`
          - `inFlightStartedElapsed = lastQueryElapsed = now`、`refreshPending = false`
          - `gen = modeGeneration`、`stamp = commandStamp` を記録する。
     2. ロックの外で、次のどちらかをする:
        - 予約する場合: `watchdog.schedule(deferredTask, delay, ms)`。deferredTask は `modeLock` 内で `deferredScheduled = false` にしてから `runPendingModeRefresh()` を呼ぶ。
        - 開始した場合:
          - `watchdog.schedule(timeoutTask(id), MODE_QUERY_TIMEOUT_MS, ms)`
          - `link.sendCommand(RemoteRules.COMMAND_PREPARE, null, receiver)` を呼ぶ。receiver は `new ResultReceiver(null) { onReceiveResult(code, data) → onModesReply(id, gen, stamp, code, data) }`。
          - `sendCommand` が false を返したら、`modeLock` 内で `if (inFlightId == id) inFlightId = 0` にする。
     3. `running` が false、または `watchdog` が null のときは何もしない。`schedule` の `RejectedExecutionException` (停止中) は Throwable で握りつぶし、`deferredScheduled` を false に戻す。
  5. `private void runPendingModeRefresh()` を実装する。
     - `modeLock` 内で `refreshPending` が false なら return する。
     - ロックの外で、`host.activePackage()` が `Const.PKG_AKMUSIC` で、`host.link(pkg)` が非 null かつ `isConnected()` なら、`requestModeRefresh(link, false, 0)` を呼ぶ。
     - そうでなければ、`modeLock` 内で `refreshPending = false` にする。
  6. `private void onModeQueryTimeout(long id)` を実装する (watchdog スレッドで動く)。
     - `modeLock` 内で、`inFlightId == id` なら `inFlightId = 0` にし、`pending = refreshPending` を記録する。
     - ロックの外で、`pending` なら `runPendingModeRefresh()` を呼ぶ。
  7. `private void onModesReply(long id, int gen, long stamp, int code, Bundle data)` を実装する (binder スレッドで動く)。
     1. ロックの外で Bundle を読む。次をすべて満たすときだけ有効とし、`s`/`r` に値を取り出す:
        - `code == 0`、`data != null`
        - `containsKey(EXTRA_SHUFFLE)` と `containsKey(EXTRA_REPEAT)`
        - `s = data.getInt(EXTRA_SHUFFLE, -1)`、`r = data.getInt(EXTRA_REPEAT, -1)` が `validShuffle(s)` かつ `validRepeat(r)`
        - Bundle の読み取りで出た Throwable は「無効」として扱う。
     2. `modeLock` 内で、次の順に処理する:
        - `accept = RemoteRules.acceptModeReply(id, inFlightId, gen, modeGeneration, stamp, commandStamp)` を計算する。
        - `inFlightId == id` なら `inFlightId = 0` にする。
        - `accept` かつ有効なら:
          - `changed = (s != shuffleMode || r != repeatMode)` を計算する。
          - `shuffleMode = s`、`repeatMode = r`、`modesAtElapsed = now`、`modesVersion++` にする。
        - `modeLock.notifyAll()` を呼ぶ。
        - `pending = refreshPending` を記録する。
     3. ロックの外で、`changed` なら `notifyChanged()` を呼ぶ。`broadcastStatus()` を直接呼んではいけない (binder スレッドで status を作らない)。
        `pending` なら `runPendingModeRefresh()` を呼ぶ。
  8. `private void pollModeTriggers()` を実装する。
     - 次のどれかなら何もしない: pkg が AKMusic でない、link が null、`!isConnected()`。
     - `MediaMetadata md = link.currentMetadata(); long mid = md == null ? -1L : mediaId(md);` (既存の static `mediaId(MediaMetadata)` を使う)
     - `modeLock` 内で、`need = syncModeLinkLocked(link)` を計算する。`mid != seenMediaId` なら `seenMediaId = mid`、`need = true` にする。
     - ロックの外で、`need` なら `requestModeRefresh(link, false, 0)` を呼ぶ。
     - `notifyChanged()` が pusher に投げる Runnable の中で、`pushPending.set(false)` の直後、`if (running) broadcastStatus();` の前に呼ぶ。
       既存の try ブロックの内側に置き、例外は既存の catch で拾わせる。
  9. `buildStatusJson()` で、`"deviceName"` の後・`"serverTimeMs"` の前に次を追加する:
     ```
     ,"shuffleMode":<0|1|null>,"repeatMode":<0|1|2|null>
     ```
     - `private void appendModesJson(StringBuilder json, String pkg, PlayerLink link, boolean connected)` を作る。
     - 最初に `if (!Const.PKG_AKMUSIC.equals(pkg) || link == null || !connected)` を判定し、真なら両方 null を書いて即 return する。
       このとき `modeLock` も `syncModeLinkLocked` も `requestModeRefresh` も使わない。AKMusic 以外に PREPARE を送ったり、AKMusic のキャッシュを壊したりしないため。
     - AKMusic の場合は、`modeLock` 内で `link == modeLink && link.generation() == modeGeneration` のときだけ、キャッシュ値 (-1 は null) を出す。それ以外は両方 null。
     - 同じロック区間で lazy refresh の要否を決める。`isStale(modesAtElapsed, now, MODE_STALE_MS)` かつ `isStale(lastQueryElapsed, now, MODE_STALE_MS)` のときに要とする (link が変わっていても要)。
     - ロックの外で `requestModeRefresh(link, false, 0)` を呼ぶ。決して待たない。
  10. `doControl` の shuffle/repeat の分岐を `controlMode(link, "shuffle".equals(action), command); return;` に置き換え、
      新メソッド `private void controlMode(PlayerLink link, boolean shuffle, RemoteRules.Command command) throws HttpError` を実装する。
      `synchronized (modeControlLock)` の中で、次の手順を行う:
      1. `target` を決める:
         - `command.mode != null` なら `target = command.mode`。
         - そうでなければ `Integer current = awaitCurrentMode(link, shuffle)` を呼ぶ。null なら `throw new HttpError(503, "player_unavailable")`。
           非 null なら `target = shuffle ? nextShuffle(current) : nextRepeat(current)`。
      2. `Bundle extras = new Bundle(); extras.putInt(shuffle ? EXTRA_SHUFFLE : EXTRA_REPEAT, target);`
      3. `link.sendCustomAction(shuffle ? CUSTOM_SHUFFLE : CUSTOM_REPEAT, extras)` を呼ぶ。false なら 503 `player_unavailable`。
      4. `recordCommandedMode(link, shuffle, target)` を呼ぶ。`modeLock` 内で次を行う:
         - `syncModeLinkLocked(link)` を呼ぶ。
         - 該当するモードだけを target に更新する。
         - `modesAtElapsed = lastCommandElapsed = now`、`commandStamp++`、`modesVersion++`、`modeLock.notifyAll()`。
      5. ロックの外で `notifyChanged()` を呼び、`requestModeRefresh(link, false, MODE_POST_CONTROL_DELAY_MS)` を呼ぶ。
  11. `private Integer awaitCurrentMode(PlayerLink link, boolean shuffle)` を実装する。`modeControlLock` を握った HTTP ワーカースレッドから呼ぶ。
      1. `modeLock` 内で `syncModeLinkLocked(link)` を呼び、`startVersion = modesVersion` を記録する。
         `!isStale(lastCommandElapsed, now, MODE_POST_CONTROL_DELAY_MS)` で該当するモードが既知なら、その値 (直前に送った値) を即座に返す。
         この間はクエリが遅延されるので、待っても意味がない。
      2. ロックの外で `requestModeRefresh(link, true, 0)` を呼ぶ。in-flight があれば pending になり、その応答を待つことになる。
      3. `modeLock` 内で、deadline (`now + MODE_WAIT_MS`) まで次をループする:
         - `modesVersion != startVersion`、かつ link と generation が一致し、該当するモードが -1 でなければ、その値を返す。
         - そうでなければ `modeLock.wait(残り時間)`。`InterruptedException` を受けたら `Thread.currentThread().interrupt()` してループを抜ける。
      4. 時間切れ後は、`!isStale(modesAtElapsed, now, MODE_STALE_MS)` かつ link が一致してモードが既知なら、その値を返す。それ以外は null を返す。
      5. `modeLock` 以外のロックを握ったまま wait してはいけない (`modeControlLock` は可。コールバックはこれを取らない)。
  12. 時刻はすべて `SystemClock.elapsedRealtime()` で取る。無名クラスで書き、ラムダは使わない。既存の他のコントロール (play/seek/jumpToIndex など) の挙動は変えない。
- Acceptance:
  - `{"action":"repeat"}` は、PREPARE で得た現在値 (500ms 以内に応答がなければ 3 秒以内のキャッシュ) の次の巡回値を、`CUSTOM_ACTION_PLAY_EXTRA_REPEAT` に入れて送る。shuffle も同様。
  - モードが不明なら、何も送らず 503 `player_unavailable` を返す。
  - `{"action":"shuffle","value":1}` は、PREPARE を待たずに extras `CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE=1` で送る。
  - RemoteServer.java に `sendCustomAction(RemoteRules.CUSTOM_SHUFFLE, null)` / `sendCustomAction(RemoteRules.CUSTOM_REPEAT, null)` が残っていない。
  - status JSON に `shuffleMode` と `repeatMode` があり、AKMusic 以外では null。
  - `buildStatusJson` は待機もブロッキングもしない。`modeLock` を握ったまま binder IPC・notify・schedule・他のロックの取得をしない。
  - 応答の処理では `acceptModeReply` を通し、変化したときだけ `notifyChanged()` を呼ぶ。
  - in-flight は 1500ms で必ず解除され、pending のリフレッシュは応答・タイムアウト・遅延タスクのどれかで実行される。
  - `bash verify/run_all.sh` が `ALL VERIFY PASS` で終わる。
- Verify: `bash verify/run_all.sh && ! grep -nE 'CUSTOM_(SHUFFLE|REPEAT), null' scrobbler/src/com/akscrobble/RemoteServer.java && grep -q '"shuffleMode"' scrobbler/src/com/akscrobble/RemoteServer.java && grep -q '"repeatMode"' scrobbler/src/com/akscrobble/RemoteServer.java`
