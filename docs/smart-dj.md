# Smart DJ

Smart DJ is an Asteri feature on Android. It picks what plays next and mixes every transition like a DJ. The Smart DJ screen opens from the card under the Home chips.

## Sessions

A session starts in one of three ways:

- **Start from this song** plays a radio queue that follows the current song.
- **Let me choose** plays the same queue and lists the next three songs on the Smart DJ screen. Tapping one moves it to play next; otherwise the first one plays.
- **Mix my queue** keeps the playlist or queue that is playing and reorders its upcoming songs for small tempo steps, using tempos Smart DJ learned earlier. Songs without a known tempo keep their order after the known ones.

`SmartDj` in `shared/.../smartdj/SmartDj.kt` holds the session state. While a session runs, Android treats crossfade as enabled and same-album gapless playback as disabled, so every transition prepares the next song on its own player. Stopping the session restores the user's crossfade preferences. Learned tempos are stored per song in `smartDjTempoCache`, which backups do not carry.

## Analysis

Each Android player has a `SmartDjDeckAudioProcessor` in its PCM chain, after normalization and before silence skipping and Sonic, so it sees the song's own timeline. During a session it feeds `SmartDjAnalyzer`, which works in 10 ms hops:

- Loudness: a running average for the song and the last 2.5 seconds.
- Onsets: rises in the low band below 150 Hz plus half the full-band rise.
- Tempo: autocorrelation of 12 seconds of onsets between 70 and 180 BPM, with a prior around 120 BPM against half and double time.
- Beat grid: a weighted comb search over period and phase, which keeps the newest beats aligned when the period estimate is slightly off.

On synthetic tracks between 92 and 140 BPM the tempo error stays below 0.05 % and the beat anchor within 7.5 ms. A 174 BPM track reads as 87 BPM, which tempo matching treats as the same grid. Real recordings have not been measured.

## Transitions

`SmartDjPlanner` decides when and how to mix:

- The fade lasts 16 beats in Smart mode and 32 in Beatmatch mode, 3 to 20 seconds, and at most a third of the song. Without a confident tempo it lasts 9 seconds.
- After 30 seconds of a song, a drop of 9 dB below its average within the last 35 seconds counts as the outro, and the mix starts there.
- Volumes follow DJ curves: the incoming song reaches full level by the middle while the outgoing one holds, then the outgoing song falls away.
- The bass swap moves a 200 Hz high-pass from the incoming to the outgoing song in the middle third, so the two never stack their low end. The outgoing song gets a damped echo-out unless the mix started in a quiet outro.

Beatmatch mode starts the incoming song 8 seconds early at zero volume so its deck learns the beat grid. The planner then matches its tempo within 8 %, trying half and double time, and nudges it by at most 4 % until the beats line up. Sonic keeps the pitch the user chose. After the transition the song returns to its own tempo over 8 seconds. When either tempo is unknown, the transition mixes without tempo changes.

Mix style is chosen on the Smart DJ screen, and from the player menu while a session runs.

## Verification

The analyzer, planner and deck effects were checked on synthetic audio outside the app. Listening tests on devices, and measurements on real songs, are still needed for tempo detection, outro timing, phase alignment, the echo level and CPU use.
