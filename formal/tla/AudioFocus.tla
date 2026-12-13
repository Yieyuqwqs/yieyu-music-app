---------------------------- MODULE AudioFocus ----------------------------
(***************************************************************************)
(* AudioInterruptionPolicy.kt 的 TLA+ 模型（HEAD 1f8febe 时的纯状态机）。   *)
(*                                                                         *)
(* 抽离原则：一一对应，不发明策略。                                        *)
(*   Kotlin 状态      behavior / pauseOnNoisy / isDucked /                 *)
(*                    resumeOnGain / focusHeld                             *)
(*   Kotlin 入口      onUserPlay / onRequestResult / onUserPause /         *)
(*                    onStop / onFocusChange / onNoisy /                   *)
(*                    onSettingsChanged                                    *)
(*   Kotlin 输出      Decision 的六个字段，存入 lastDecision               *)
(*   环境变量         intendsPlay 以及每次入口的实参，由环境任意选择；     *)
(*                    入口之间不加任何调用顺序约束（见 README：这是比     *)
(*                    真实 Controller 更强的过近似，证得住才算数）。       *)
(*                                                                         *)
(* 幽灵变量（不影响策略，只为把「上一步发生了什么」写成状态不变量）：      *)
(*   lastAction / prev —— 上一入口及其执行前的状态快照（含 intendsPlay）；  *)
(*   resumeCause       —— resumeOnGain 是被谁武装的，清除时回到 "None"。   *)
(*                                                                         *)
(* duckFactor 用百分比整数表示：20 = DUCK_FACTOR(0.2f)，100 = 1f，        *)
(* 避免 TLC 对实数的有限支持；语义与 Kotlin 完全一致。                     *)
(***************************************************************************)

VARIABLES
    behavior,       \* AudioFocusBehavior: "PAUSE" | "DUCK" | "NONE"
    pauseOnNoisy,   \* 耳机拔出是否暂停
    isDucked,       \* 当前是否压低中
    resumeOnGain,   \* 临时打断暂停中、等 GAIN 自动续播
    focusHeld,      \* 我们自认为持有焦点
    resumeCause,    \* 幽灵：resumeOnGain 的武装来源
    lastAction,     \* 幽灵：上一入口名
    lastDecision,   \* 幽灵：上一入口返回的 Decision
    prev            \* 幽灵：上一入口执行前的快照 + intendsPlay 实参

vars == <<behavior, pauseOnNoisy, isDucked, resumeOnGain, focusHeld,
          resumeCause, lastAction, lastDecision, prev>>

Behaviors == {"PAUSE", "DUCK", "NONE"}
Causes == {"None", "Delayed", "Transient", "CanDuckPause",
           "SettingsDuckToPause"}
ArmedCauses == Causes \ {"None"}
ActionNames == {"Init", "UserPlay", "Granted", "Delayed", "Failed",
                "UserPause", "Stop", "Gain", "Loss", "LossTransient",
                "CanDuck", "Noisy", "SettingsChanged"}

DuckPercent == 20   \* AudioInterruptionPolicy.DUCK_FACTOR = 0.2f
FullPercent == 100  \* 1f，不压

DecisionType == [pause: BOOLEAN, resume: BOOLEAN,
                 duckFactor: {DuckPercent, FullPercent},
                 requestFocus: BOOLEAN, abandonFocus: BOOLEAN,
                 clearPlayIntent: BOOLEAN]

PrevType == [behavior: Behaviors, pauseOnNoisy: BOOLEAN,
             isDucked: BOOLEAN, resumeOnGain: BOOLEAN,
             focusHeld: BOOLEAN, resumeCause: Causes,
             intendsPlay: BOOLEAN]

\* 对应 Kotlin 的 decision() 私有函数：duckFactor 由「调用时刻的 isDucked」
\* 决定。逐入口核对过：每个入口都在 isDucked 定稿之后才调 decision()，
\* 所以这里传的 ducked 恒为该入口的后置 isDucked。
MakeDecision(ducked, pause, resume, requestFocus, abandonFocus,
             clearPlayIntent) ==
    [pause |-> pause, resume |-> resume,
     duckFactor |-> IF ducked THEN DuckPercent ELSE FullPercent,
     requestFocus |-> requestFocus, abandonFocus |-> abandonFocus,
     clearPlayIntent |-> clearPlayIntent]

Neutral(ducked) == MakeDecision(ducked, FALSE, FALSE, FALSE, FALSE, FALSE)

Snapshot(intendsPlay) ==
    [behavior |-> behavior, pauseOnNoisy |-> pauseOnNoisy,
     isDucked |-> isDucked, resumeOnGain |-> resumeOnGain,
     focusHeld |-> focusHeld, resumeCause |-> resumeCause,
     intendsPlay |-> intendsPlay]

\* 每个入口的第一件事：记下自己是谁、执行前是什么样（幽灵，不影响策略）
RecordStep(action, intendsPlay) ==
    /\ lastAction' = action
    /\ prev' = Snapshot(intendsPlay)

-----------------------------------------------------------------------------
(* 初始状态：构造器参数任意（默认 PAUSE / true 只是其中一种），其余为假。 *)
Init ==
    /\ behavior \in Behaviors
    /\ pauseOnNoisy \in BOOLEAN
    /\ isDucked = FALSE
    /\ resumeOnGain = FALSE
    /\ focusHeld = FALSE
    /\ resumeCause = "None"
    /\ lastAction = "Init"
    /\ lastDecision = Neutral(FALSE)
    /\ prev = [behavior |-> behavior, pauseOnNoisy |-> pauseOnNoisy,
               isDucked |-> FALSE, resumeOnGain |-> FALSE,
               focusHeld |-> FALSE, resumeCause |-> "None",
               intendsPlay |-> FALSE]

-----------------------------------------------------------------------------
(* onUserPlay()：先取消旧的自动续播约定；NONE 档放弃焦点、不请求；        *)
(* 其余档位未持有才请求。                                                  *)
UserPlay ==
    /\ RecordStep("UserPlay", FALSE)
    /\ resumeOnGain' = FALSE
    /\ resumeCause' = "None"
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ IF behavior = "NONE"
         THEN /\ isDucked' = FALSE
              /\ focusHeld' = FALSE
              /\ lastDecision' = MakeDecision(FALSE, FALSE, FALSE,
                                              FALSE, focusHeld, FALSE)
         ELSE /\ UNCHANGED <<isDucked, focusHeld>>
              /\ lastDecision' = MakeDecision(isDucked, FALSE, FALSE,
                                              ~focusHeld, FALSE, FALSE)

(* onRequestResult(GRANTED / DELAYED / FAILED) *)
RequestGranted ==
    /\ RecordStep("Granted", FALSE)
    /\ focusHeld' = TRUE
    /\ UNCHANGED <<behavior, pauseOnNoisy, isDucked,
                   resumeOnGain, resumeCause>>
    /\ lastDecision' = Neutral(isDucked)

RequestDelayed ==
    /\ RecordStep("Delayed", FALSE)
    /\ resumeOnGain' = TRUE
    /\ resumeCause' = "Delayed"
    /\ UNCHANGED <<behavior, pauseOnNoisy, isDucked, focusHeld>>
    /\ lastDecision' = MakeDecision(isDucked, TRUE, FALSE,
                                    FALSE, FALSE, FALSE)

RequestFailed ==
    /\ RecordStep("Failed", FALSE)
    /\ focusHeld' = FALSE
    /\ resumeOnGain' = FALSE
    /\ resumeCause' = "None"
    /\ UNCHANGED <<behavior, pauseOnNoisy, isDucked>>
    /\ lastDecision' = MakeDecision(isDucked, TRUE, FALSE,
                                    FALSE, FALSE, TRUE)

(* onUserPause() 与 onStop()（后者在 Kotlin 里直接委托前者） *)
UserPauseOrStop(action) ==
    /\ RecordStep(action, FALSE)
    /\ resumeOnGain' = FALSE
    /\ resumeCause' = "None"
    /\ isDucked' = FALSE
    /\ focusHeld' = FALSE
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ lastDecision' = MakeDecision(FALSE, FALSE, FALSE,
                                    FALSE, focusHeld, FALSE)

-----------------------------------------------------------------------------
(* onFocusChange(event, intendsPlay)。GAIN 分支在 Kotlin 里不用            *)
(* intendsPlay，这里照抄：实参只进 prev 快照，不参与转移。                 *)

Gain(intendsPlay) ==
    /\ RecordStep("Gain", intendsPlay)
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ IF ~focusHeld /\ ~resumeOnGain /\ ~isDucked
         THEN \* 迟到/无关的 GAIN：不认领焦点、不续播（Kotlin 注释原意）
              /\ UNCHANGED <<isDucked, resumeOnGain, focusHeld,
                             resumeCause>>
              /\ lastDecision' = Neutral(isDucked)
         ELSE \* 预期中的 GAIN：认领焦点、解除压低；压低中回来的 GAIN
              \* 只恢复音量不续播（wasDucked 时 resume = FALSE）
              /\ focusHeld' = TRUE
              /\ isDucked' = FALSE
              /\ resumeOnGain' = FALSE
              /\ resumeCause' = "None"
              /\ lastDecision' = MakeDecision(
                     FALSE, FALSE, resumeOnGain /\ ~isDucked,
                     FALSE, FALSE, FALSE)

Loss(intendsPlay) ==  \* 永久丢失：暂停、不续播、不再占焦点
    /\ RecordStep("Loss", intendsPlay)
    /\ focusHeld' = FALSE
    /\ resumeOnGain' = FALSE
    /\ resumeCause' = "None"
    /\ isDucked' = FALSE
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ lastDecision' = MakeDecision(FALSE, intendsPlay, FALSE,
                                    FALSE, FALSE, intendsPlay)

LossTransient(intendsPlay) ==  \* 来电等：暂停，打断前在播才武装续播
    /\ RecordStep("LossTransient", intendsPlay)
    /\ isDucked' = FALSE
    /\ resumeOnGain' = intendsPlay
    /\ resumeCause' = IF intendsPlay THEN "Transient" ELSE "None"
    /\ UNCHANGED <<behavior, pauseOnNoisy, focusHeld>>
    /\ lastDecision' = MakeDecision(FALSE, intendsPlay, FALSE,
                                    FALSE, FALSE, FALSE)

\* 括号不可省：= 比 \/ 结合更紧，赋值右侧裸写析取会被解析为
\* (isDucked' = isDucked) \/ intendsPlay，intendsPlay 为真时
\* isDucked' 不受约束（TLC 反例 run 49077074472，DuckConsistency）
CanDuck(intendsPlay) ==  \* 可压低的临时打断，按档位分流
    /\ RecordStep("CanDuck", intendsPlay)
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ IF behavior = "DUCK"
         THEN /\ isDucked' = (isDucked \/ intendsPlay)
              /\ UNCHANGED <<resumeOnGain, focusHeld, resumeCause>>
              /\ lastDecision' = Neutral(isDucked \/ intendsPlay)
         ELSE IF behavior = "PAUSE"
         THEN /\ isDucked' = FALSE
              /\ resumeOnGain' = intendsPlay
              /\ resumeCause' = IF intendsPlay
                                   THEN "CanDuckPause" ELSE "None"
              /\ UNCHANGED <<focusHeld>>
              /\ lastDecision' = MakeDecision(FALSE, intendsPlay, FALSE,
                                              FALSE, FALSE, FALSE)
         ELSE \* NONE 共同播放：完全不干预
              /\ UNCHANGED <<isDucked, resumeOnGain, focusHeld,
                             resumeCause>>
              /\ lastDecision' = Neutral(isDucked)

-----------------------------------------------------------------------------
(* onNoisy(intendsPlay)：开关关或没在播则不干预；否则暂停、清意图、       *)
(* 放弃焦点、不武装续播（重新插上不突然出声）。                            *)
Noisy(intendsPlay) ==
    /\ RecordStep("Noisy", intendsPlay)
    /\ UNCHANGED <<behavior, pauseOnNoisy>>
    /\ IF ~pauseOnNoisy \/ ~intendsPlay
         THEN /\ UNCHANGED <<isDucked, resumeOnGain, focusHeld,
                             resumeCause>>
              /\ lastDecision' = Neutral(isDucked)
         ELSE /\ resumeOnGain' = FALSE
              /\ resumeCause' = "None"
              /\ isDucked' = FALSE
              /\ focusHeld' = FALSE
              /\ lastDecision' = MakeDecision(FALSE, TRUE, FALSE,
                                              FALSE, focusHeld, TRUE)

-----------------------------------------------------------------------------
(* onSettingsChanged(newBehavior, newPauseOnNoisy, intendsPlay)：         *)
(* 分支顺序与 Kotlin 一致——切 NONE、从 NONE 切回、压低中切 PAUSE、其余。  *)
SettingsChanged(newBehavior, newPauseOnNoisy, intendsPlay) ==
    /\ RecordStep("SettingsChanged", intendsPlay)
    /\ behavior' = newBehavior
    /\ pauseOnNoisy' = newPauseOnNoisy
    /\ IF newBehavior = "NONE"
         THEN /\ isDucked' = FALSE
              /\ resumeOnGain' = FALSE
              /\ resumeCause' = "None"
              /\ focusHeld' = FALSE
              /\ lastDecision' = MakeDecision(FALSE, FALSE, FALSE,
                                              FALSE, focusHeld, FALSE)
         ELSE IF behavior = "NONE" /\ intendsPlay /\ ~focusHeld
         THEN /\ UNCHANGED <<isDucked, resumeOnGain, focusHeld,
                             resumeCause>>
              /\ lastDecision' = MakeDecision(isDucked, FALSE, FALSE,
                                              TRUE, FALSE, FALSE)
         ELSE IF isDucked /\ newBehavior = "PAUSE"
         THEN /\ isDucked' = FALSE
              /\ resumeOnGain' = intendsPlay
              /\ resumeCause' = IF intendsPlay
                                   THEN "SettingsDuckToPause" ELSE "None"
              /\ UNCHANGED <<focusHeld>>
              /\ lastDecision' = MakeDecision(FALSE, intendsPlay, FALSE,
                                              FALSE, FALSE, FALSE)
         ELSE /\ UNCHANGED <<isDucked, resumeOnGain, focusHeld,
                             resumeCause>>
              /\ lastDecision' = Neutral(isDucked)

-----------------------------------------------------------------------------
(* 环境：任意入口、任意实参、任意顺序。真实 Controller 有调用顺序约束      *)
(* （如 onRequestResult 只在请求后同步回调），这里一律不假设——            *)
(* 在这个过近似下成立的不变量，在真实调用下必然成立。                      *)
Next ==
    \/ UserPlay
    \/ RequestGranted
    \/ RequestDelayed
    \/ RequestFailed
    \/ UserPauseOrStop("UserPause")
    \/ UserPauseOrStop("Stop")
    \/ \E intendsPlay \in BOOLEAN :
         Gain(intendsPlay) \/ Loss(intendsPlay)
         \/ LossTransient(intendsPlay) \/ CanDuck(intendsPlay)
         \/ Noisy(intendsPlay)
    \/ \E newBehavior \in Behaviors, newPauseOnNoisy \in BOOLEAN,
          intendsPlay \in BOOLEAN :
         SettingsChanged(newBehavior, newPauseOnNoisy, intendsPlay)

\* 无公平性假设：不声称任何活性（GAIN 可能永远不来，续播不是义务）。
Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* 不变量。凡涉及「上一步」的断言都读 lastAction / prev / resumeCause，   *)
(* 这样纯状态不变量就能表达「永不无故续播」这类时序性质：                 *)
(* 续播只可能由 GAIN 触发且要求事前已武装（NoUncausedResume），而武装     *)
(* 只来自四个来源（ResumeArmingConsistency + 各入口定义），拔耳机/永久    *)
(* 丢失/用户暂停/请求被拒都会解除武装（下面四条）——三者合起来即           *)
(* 「这些事件之后，不经重新武装绝不自动续播」。                           *)
-----------------------------------------------------------------------------

TypeOK ==
    /\ behavior \in Behaviors
    /\ pauseOnNoisy \in BOOLEAN
    /\ isDucked \in BOOLEAN
    /\ resumeOnGain \in BOOLEAN
    /\ focusHeld \in BOOLEAN
    /\ resumeCause \in Causes
    /\ lastAction \in ActionNames
    /\ lastDecision \in DecisionType
    /\ prev \in PrevType

\* duck 一致性：压低状态与输出系数永远同进同退
DuckConsistency == isDucked <=> lastDecision.duckFactor = DuckPercent

\* 只有 DUCK 档能处于压低中（切档/暂停/丢失都会清掉）
DuckedOnlyInDuckBehavior == isDucked => behavior = "DUCK"

\* 武装一致性：resumeOnGain 为真当且仅当有明确的武装来源
ResumeArmingConsistency == resumeOnGain <=> resumeCause \in ArmedCauses

\* Decision 字段互斥与蕴含
PauseResumeExclusive == ~(lastDecision.pause /\ lastDecision.resume)
ResumeClearExclusive == ~(lastDecision.resume /\ lastDecision.clearPlayIntent)
RequestAbandonExclusive ==
    ~(lastDecision.requestFocus /\ lastDecision.abandonFocus)
PauseRequestExclusive == ~(lastDecision.pause /\ lastDecision.requestFocus)
ClearImpliesPause == lastDecision.clearPlayIntent => lastDecision.pause

\* 永不无故续播：续播只出现在 GAIN，且事前已武装、且当时不在压低中
NoUncausedResume ==
    lastDecision.resume =>
        /\ lastAction = "Gain"
        /\ prev.resumeOnGain
        /\ ~prev.isDucked
        /\ prev.resumeCause \in ArmedCauses

\* 续播之后：持有焦点、武装已消费、音量已恢复
ResumePostState ==
    lastDecision.resume =>
        /\ focusHeld
        /\ ~resumeOnGain
        /\ ~isDucked
        /\ resumeCause = "None"

\* NONE 档不请求焦点；且从不重复请求已持有的焦点
RequestOnlyWhenNotNone ==
    lastDecision.requestFocus => behavior # "NONE" /\ ~prev.focusHeld

\* 放弃焦点之后确实不持有
AbandonImpliesNotHeld == lastDecision.abandonFocus => ~focusHeld

\* 用户暂停/停止后不持有焦点、不武装、不压低，该放弃的都放弃了
UserPauseReleasesFocus ==
    lastAction \in {"UserPause", "Stop"} =>
        /\ ~focusHeld
        /\ ~resumeOnGain
        /\ ~isDucked
        /\ resumeCause = "None"
        /\ lastDecision.abandonFocus = prev.focusHeld

\* 永久丢失后不自动续播：解除武装、放掉焦点，暂停与清意图同进同退
PermanentLossNeverResumes ==
    lastAction = "Loss" =>
        /\ ~focusHeld
        /\ ~resumeOnGain
        /\ ~isDucked
        /\ resumeCause = "None"
        /\ lastDecision.pause = prev.intendsPlay
        /\ lastDecision.clearPlayIntent = prev.intendsPlay
        /\ ~lastDecision.resume

\* 拔耳机（生效时）后不自动续播：暂停 + 清意图 + 放弃焦点 + 解除武装
NoisyNeverResumes ==
    (lastAction = "Noisy" /\ prev.pauseOnNoisy /\ prev.intendsPlay) =>
        /\ lastDecision.pause
        /\ lastDecision.clearPlayIntent
        /\ lastDecision.abandonFocus = prev.focusHeld
        /\ ~focusHeld
        /\ ~resumeOnGain
        /\ ~isDucked
        /\ resumeCause = "None"

\* 拔耳机（开关关/没在播）完全不干预：状态与 Decision 均不变
NoisyDisabledIsNeutral ==
    (lastAction = "Noisy" /\ ~(prev.pauseOnNoisy /\ prev.intendsPlay)) =>
        /\ behavior = prev.behavior
        /\ pauseOnNoisy = prev.pauseOnNoisy
        /\ isDucked = prev.isDucked
        /\ resumeOnGain = prev.resumeOnGain
        /\ focusHeld = prev.focusHeld
        /\ ~lastDecision.pause
        /\ ~lastDecision.resume
        /\ ~lastDecision.requestFocus
        /\ ~lastDecision.abandonFocus
        /\ ~lastDecision.clearPlayIntent

\* 请求被拒不硬播；延迟授予先暂停并武装续播
FailedNeverResumes ==
    lastAction = "Failed" =>
        /\ lastDecision.pause
        /\ lastDecision.clearPlayIntent
        /\ ~focusHeld
        /\ ~resumeOnGain
        /\ resumeCause = "None"

DelayedArmsResume ==
    lastAction = "Delayed" =>
        /\ lastDecision.pause
        /\ ~lastDecision.clearPlayIntent
        /\ resumeOnGain
        /\ resumeCause = "Delayed"

\* 迟到/无关的 GAIN 被忽略：不认领焦点、不续播、音量正常
UnexpectedGainIgnored ==
    (lastAction = "Gain" /\ ~prev.focusHeld /\ ~prev.resumeOnGain
        /\ ~prev.isDucked) =>
        /\ ~focusHeld
        /\ ~lastDecision.resume
        /\ lastDecision.duckFactor = FullPercent

\* 预期中的 GAIN：认领焦点、解除压低/武装；续播当且仅当事前武装且未压低
ExpectedGainResumesExactlyWhenArmed ==
    (lastAction = "Gain"
        /\ (prev.focusHeld \/ prev.resumeOnGain \/ prev.isDucked)) =>
        /\ focusHeld
        /\ ~isDucked
        /\ ~resumeOnGain
        /\ resumeCause = "None"
        /\ lastDecision.resume = (prev.resumeOnGain /\ ~prev.isDucked)

\* 临时打断只在打断前有播放意图时武装续播（没在播不能自己响）
TransientArmsOnlyWhenIntending ==
    lastAction = "LossTransient" =>
        /\ resumeOnGain = prev.intendsPlay
        /\ lastDecision.pause = prev.intendsPlay
        /\ ~lastDecision.clearPlayIntent
        /\ ~isDucked

CanDuckPauseArmsOnlyWhenIntending ==
    (lastAction = "CanDuck" /\ prev.behavior = "PAUSE") =>
        /\ resumeOnGain = prev.intendsPlay
        /\ lastDecision.pause = prev.intendsPlay
        /\ ~isDucked

\* DUCK 档可压低打断：只压音量，绝不暂停/续播
CanDuckDuckOnlyLowersVolume ==
    (lastAction = "CanDuck" /\ prev.behavior = "DUCK") =>
        /\ isDucked = (prev.isDucked \/ prev.intendsPlay)
        /\ ~lastDecision.pause
        /\ ~lastDecision.resume

\* NONE 档可压低打断：状态原样不动
CanDuckNoneIsNeutral ==
    (lastAction = "CanDuck" /\ prev.behavior = "NONE") =>
        /\ behavior = prev.behavior
        /\ isDucked = prev.isDucked
        /\ resumeOnGain = prev.resumeOnGain
        /\ focusHeld = prev.focusHeld

\* 切到共同播放 / NONE 档点播放：放掉焦点、解除武装与压低、不请求
SettingsToNoneReleases ==
    (lastAction = "SettingsChanged" /\ behavior = "NONE") =>
        /\ ~focusHeld
        /\ ~resumeOnGain
        /\ ~isDucked
        /\ ~lastDecision.requestFocus
        /\ lastDecision.abandonFocus = prev.focusHeld

UserPlayInNoneReleases ==
    (lastAction = "UserPlay" /\ behavior = "NONE") =>
        /\ ~focusHeld
        /\ ~isDucked
        /\ ~lastDecision.requestFocus
        /\ lastDecision.abandonFocus = prev.focusHeld

\* 用户主动播放取消旧的自动续播约定（播不播由这次请求结果决定）
UserPlayClearsArming ==
    lastAction = "UserPlay" => ~resumeOnGain /\ resumeCause = "None"

=============================================================================
