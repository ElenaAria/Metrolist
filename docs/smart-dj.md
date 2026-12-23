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

Beatmatch mode starts the incoming song 8 seconds early at zero volume so its deck learns the beat grid. The planner then matches its tempo within 6 %, trying half and double time, and nudges it by at most 2 % until the beats line up. Live tempos are only matched at a confidence of 0.5 or more. Sonic keeps the pitch the user chose. After the transition the song keeps the matched tempo and returns to its own tempo over 60 seconds in steps of at most 0.25 %, because every tempo change makes Media3 drain and restart the audio processors. The next mix starts from the tempo the audible song plays at, so no deck jumps in speed. When either tempo is unknown, the transition mixes without tempo changes.

Mix style is chosen on the Smart DJ screen or in the player menu. The player menu also turns Smart DJ on for the queue that is playing, without leaving it, and offers **Mix now** while a session runs.

## Whole-song maps

While a session runs, `SmartDjSongMapper` maps the audible song and the prepared next song as a whole. It completes the song's capture in `DirectPlaybackCache`, copies it to a temporary file, decodes it with `MediaExtractor` and `MediaCodec` and feeds `SmartDjSongAnalyzer`. The map holds the tempo, one beat grid fitted over the whole song, the end of the leading silence, where the song first and last reaches its typical loudness (intro end and outro start, within 4 dB of the median second), the start of the trailing silence and the strongest early rise of at least 5 dB as the drop. The last 24 maps stay in memory. Songs that are not captured completely, such as some SABR streams, keep the live analysis.

On a synthetic 193-second song the map took 57 ms on the build machine and found the tempo within 0.3 %, the structure within 1 to 2 seconds and the grid within 8 ms. Decoding time on phones has not been measured.

When both songs are mapped, `SmartDjPlanner.bestTransition` replaces the time-based planning:

- The fade starts on a 32-beat phrase boundary (16 for songs under 2.5 minutes). A long outro that fits the fade carries it; otherwise the fade takes the last loud phrase before the outro. It always ends before the trailing silence.
- A blend lays the incoming intro over the outgoing outro: it lasts as many whole 8-beat bars of the intro as fit, 16 to 32 beats, and the incoming song enters so that its intro ends as the fade ends.
- A cut enters the incoming song so that the switch lands on its drop. A vinyl stop and an echo-out bring the incoming song in close to its intro end or drop.
- Far-apart tempos choose echo-out or a vinyl stop, about a quarter of transitions into a song with a drop become cuts, and a long intro chooses a blend.
- In Beatmatch mode the incoming tempo is matched from the two grids. The phase error left after the muted preroll sets the nudge, with no live analysis needed.

The live panel shows the suggested style, the out and in points, the length, both tempos and the reasons. Picking a style plans the transition again with that style. **Mix now** uses the suggested plan.

## Timing

A session checks every 50 ms whether the next mix is due, also with the screen off. The incoming song starts muted up to 2.5 seconds ahead of the fade (1 second for **Mix now**), or later when its cue is closer to its start, so its first beats are not lost. The planner compares where it is with where it has to be when the fade starts, and corrects the difference with up to 10 % speed while nobody hears it. If a seek or a late analysis passed the planned moment, the mix waits for the last beat from which the fade still fits.

Android renders audio up to 750 ms before it is heard. `setSmartDjFade` therefore publishes the progress together with the song position it belongs to, negative before the fade starts. `PcmCrossfade` and the decks work out the progress of each block from its own place in the song, so volumes, filters, echo and effects meet at the same moment. Players with separate audio sessions use player volume for the fade. The crossfader is applied to newly rendered audio, so on a shared session it is heard with that delay.

A tempo change flushes the audio processors without moving the song. The deck recognizes this by the position and keeps its effects and its analysis; only a seek or a new song resets them.

## Starting a session

The Smart DJ screen has a song search. Picking a result starts a session with recommendations that follow that song, as **Start from this song** does for the song that is playing.

## Genres, keys and refinements

`SmartDjSongAnalyzer` also measures a song's key, vocal sections, bass share, onset density, tempo stability and chorus. `SmartDjKeyDetector` builds a chromagram with Goertzel filters over C3..B6 on every other 4096-sample frame at about 11 kHz and picks the best Krumhansl-Kessler key; keys are compared on the Camelot wheel. Vocals are guessed from the mid band (300 Hz..3.4 kHz): its share of the song and how much it flickers within each second, against the song's medians. Tempo stability is the share of six windows whose local tempo agrees within 1.5 %.

`SmartDjGenre.classify` guesses a family from those features. It is a mixing hint, not a catalogue label:

| Family | Guess | Rules |
| --- | --- | --- |
| Electronic | Steady 115..152 BPM, confident grid, sparse onsets, and an intro or outro of at least 20 seconds | Blends of 16 to 64 beats from the incoming intro, phrase alignment, build-up loop, 32-beat filter sweeps for trance-like songs |
| Hip-hop | Bass share of 0.45 or more at 70..100 BPM, or half-time 130..175 | 8 to 16 beats, blends and cuts, echo-outs, rewinds only between two hip-hop songs, early bass swap so 808s never overlap, optional chorus entry |
| Pop | Steady tempo without the other traits | 16- to 32-beat blends with echo-out |
| Free tempo | Tempo stability under 0.67 | No beatmatching, echo-outs or 8-second fades at the quietest moment of the last 15 seconds before the fade must start, later seconds preferred |
| Rock | Dense onsets without heavy bass | Short blends or cuts on the beat, long live endings skipped |
| Chill | Slow and sparse | 14-second fades without bass swap, echo or three-band EQ |

A blend is no longer than the incoming song's family allows, so a club track into a vocal pop song blends for at most 32 beats, and no blend is longer than 30 seconds. Blends carry most transitions in every family; effects are picked less often. A mix never starts before 60 % of the song or more than 45 seconds before the fade would have to start.

On top of the family rules:

- **Key matching** reports matching keys and keeps clashing keys (three or more Camelot steps apart) to 8-beat overlaps, also in families with longer blends.
- **Vocal avoidance** moves a blend by 8 beats, or shortens it from the front, when both songs' vocal scores during the fade exceed 3 dB.
- **Loudness matching** starts a louder incoming song at the outgoing level (down to half the volume) and raises it to its own level over ten seconds after the mix. It compares the levels after audio normalization.
- **Three-band EQ** brings the incoming highs in first (high shelf at 3 kHz from -15 dB), then the mids (bell at 1 kHz from -12 dB), while the bass swap trades the lows; the outgoing song gives them up in the same order.
- **Build-up loop** captures the outgoing song's last loud four bars before a breakdown outro and repeats them under the incoming intro.
- **Rewind** plays the outgoing song's last seconds backwards, faster and faster, and the incoming song hits right after.
- **Chorus entry**, off by default, cues the incoming song at its chorus.
- **Smooth order** reorders up to six songs after the prepared next one by tempo, key, energy and genre, using the profiles of songs analyzed before. Songs Smart DJ has not analyzed keep their order.
- **Learning** raises a style's weight for a genre when the user picks it and lowers it when the user skips out of the mix or within 15 seconds after it; it follows a third of how much earlier the user presses **Mix now** than planned, up to 12 seconds, and shortens or lengthens fades by up to 20 % when the user drives the crossfader much faster or slower than planned, within the family's blend range.

Each feature has a switch under **Mix settings** on the Smart DJ screen, and learning can be reset there.

## Transition styles

Each transition has a style. With both songs mapped, `bestTransition` picks it from the family rules above. Before the maps are ready, `SmartDjPlanner.chooseStyle` picks only a blend, filter sweep or echo-out, because a cut, rewind or vinyl stop needs the song's structure to land well. It picks from the tempos of the two songs, using a tempo learned earlier for the incoming song when there is one, and makes styles used in the last transitions less likely. The user can pick the style of the next transition on the live panel instead.

| Style | Length | What it does |
| --- | --- | --- |
| Blend | 16 or 32 beats | The DJ fade with bass swap and echo-out described above |
| Filter sweep | 16 beats, 3 to 12 s | A high-pass rises to 1.5 kHz on the outgoing song while a low-pass opens from 300 Hz on the incoming one |
| Echo out | 8 beats, 3 to 8 s | The outgoing deck closes its dry signal and leaves a damped echo with 0.55 feedback; the player stays up so the repeats ring out |
| Vinyl stop | 2.5 s | The outgoing deck slows its own audio to 15 % with the pitch falling, like a platter stopping, then the incoming song drops in |
| Cut | 0.8 s | The switch in the middle lands on a beat of the outgoing song and on the incoming song's drop, taken from the whole-song grids when they are mapped |
| Rewind | 1.4 s | The outgoing deck plays its last seconds backwards, speeding up to 8 times, and the incoming song hits after it |

Matching tempos favour blends and sweeps; tempos more than 6 % apart favour echo-outs, which hide the change. Beatmatching applies to blends and filter sweeps in Beatmatch mode.

## Live panel

While a session runs, the Smart DJ screen shows both decks with title, tempo (from the whole-song map once it is ready, so it does not move while the live analysis settles), a light that pulses on each learned beat, a loudness meter and the position. Below them:

- A countdown to the next mix, or the style of the mix in progress.
- The crossfader follows the mix. Dragging it takes over: outside a mix it starts a blend at once, and inside one it sets the position. Letting go hands the fade back to Smart DJ, which continues from that point. Reaching the end finishes the transition.
- **Mix now** starts the next transition in its planned style.
- **Hold for echo** adds an echo while it is held; the repeats ring out for up to three seconds after release.
- The filter slider closes a low-pass to the left and raises a high-pass to the right. Releasing it near the middle turns it off.

The echo of a transition repeats every three quarters of a beat. The decks apply the filter and the echo to every player, so they keep working through a transition.

## Verification

The analyzer, planner and deck effects were checked on synthetic audio outside the app. The transition styles and performance effects were checked the same way: filter cutoffs, the echo-out tail, volume curves, style choice and timing. Listening tests on devices, and measurements on real songs, are still needed for tempo detection, outro timing, phase alignment, the echo levels, the vinyl stop sound and CPU use.

## Smart lists

The Smart DJ screen builds playlists from the songs Smart DJ analyzed. `SmartDjSmartLists.build` filters `SmartDj.Profiles` by tempo (half and double time count, so a 160 BPM range also takes 80 BPM songs), genre family, energy and key, takes the 100 most recently analyzed matches and orders them with `orderForFlow`. Energy is relative: the analyzed songs are split into quiet, medium and loud thirds by their typical loudness, and energy is not filtered below nine songs. Ready-made lists are running (150–180 BPM, loud), workout (120–150 BPM, loud), party (115–132 BPM, electronic, pop or hip-hop), focus (60–110 BPM, quiet), chill (chill or free-tempo families, quiet) and songs in a key next to the playing song's on the Camelot wheel. A custom list takes a tempo range and genre families. Each list plays as a finite queue, with or without Smart DJ mixing it. Song details come from the local database, so songs missing from it are left out.

With **Analyze every song** on (the default), songs played outside a Smart DJ session are mapped too, so the lists grow from everyday listening. Mapping completes the song's download, so a skipped song uses a little more data. Songs that already have a profile are not mapped again outside a session.
