# Smart DJ

Smart DJ is an Asteri feature on Android and desktop. It picks what plays next and mixes every transition like a DJ. The Smart DJ screen opens from the card under the Home chips, on desktop also from the player menu. Both apps share the screen (`shared/.../ui/screens/SmartDjScreen.kt`), the analysis and the planning; each runs the transitions on its own player.

## Sessions

A session starts in one of four ways:

- **DJ performance** plays a set: it analyzes the coming songs, picks the next one by how well it fits, and enters and leaves songs wherever it sounds good. See [DJ performance](#dj-performance).
- **Start from this song** plays a radio queue that follows the current song.
- **Let me choose** plays the same queue and lists the next three songs on the Smart DJ screen. Tapping one moves it to play next; otherwise the first one plays.
- **Mix my queue** keeps the playlist or queue that is playing and reorders its upcoming songs for small tempo steps, using tempos Smart DJ learned earlier. Songs without a known tempo keep their order after the known ones.

`SmartDj` in `shared/.../smartdj/SmartDj.kt` holds the session state. While a session runs, crossfade counts as enabled and same-album gapless playback as disabled, so every transition prepares the next song on its own player. Stopping the session restores the user's crossfade preferences. Learned tempos are stored per song in `smartDjTempoCache`, which backups do not carry.

## Analysis

Each Android player has a `SmartDjDeckAudioProcessor` in its PCM chain, after normalization and before silence skipping and Sonic, so it sees the song's own timeline. On desktop a `SmartDjDeck` sits between the equalizer and the tempo filter of every `AudioRenderer`. During a session both feed `SmartDjAnalyzer`, which works in 10 ms hops:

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

Mix style is chosen on the Smart DJ screen. On Android the player menu has it too, turns Smart DJ on for the queue that is playing, without leaving it, and offers **Mix now** while a session runs.

## Whole-song maps

`SmartDjSongAnalyzer` takes the decoded audio of a complete song and returns its `SmartDjSongMap`. It works in four steps:

1. `SmartDjSpectrum` measures loudness and rises in five bands every 10 ms, an attack curve every millisecond, and the chroma for the key.
2. `SmartDjBeatTracker` finds the tempo from the autocorrelation of the rises and fits one beat grid over the whole song. It rounds to a whole or half BPM only when the grid drifts by at most 30 ms over the song, then moves the grid onto the real attacks. Songs whose tempo moves get a list of beats instead.
3. `SmartDjStructure` picks the first beat of the bar, mostly from chord changes and bass, and cuts the song into sections on bar lines. It prefers sections of 4 and 8 bars and names each one intro, verse, build, peak, break or outro from its loudness and drums compared with the rest of the song.
4. From the sections follow the intro end, the outro start, the drop (the clearest step up into a peak in the first 60 %) and the chorus. Songs without a grid fall back to loudness per second.

`snap` moves a time to a beat, a bar or a phrase; phrases count from the start of the section they are in.

While a session runs, Android maps the audible song and the prepared next one, and desktop maps the audible song and the next one, or three with **Let me choose**. Android decodes with `MediaExtractor` and `MediaCodec` (`SmartDjSongMapper`), desktop with the FFmpeg decoder that also plays the song (`SmartDjFileMapper`). `readWholeSong` hands over the audio: a downloaded or cached file as it is, the capture of a song that is playing after fetching the rest, or a fresh download that stays in `DirectPlaybackCache` so the song need not be loaded again to play. With the song cache turned off the download is deleted after the analysis. Songs over 20 minutes, podcasts and live streams are not mapped.

The last 160 maps stay in memory. `SmartDjMapFiles` keeps up to 1000 more as small JSON files in the cache directory, so a song is analyzed only once; `SmartDjMapCodec.VERSION` discards them when the analysis changes. A map belongs to the audio it was made from. On Android a music video can play the audio track of its song, which starts at another moment, so the map is stored and looked up by the ID of the audio that plays.

When both songs are mapped, `SmartDjPlanner.bestTransition` replaces the time-based planning:

- The fade starts on a 32-beat phrase boundary (16 for songs under 2.5 minutes). A long outro that fits the fade carries it; otherwise the fade takes the last loud phrase before the outro. It always ends before the trailing silence.
- A blend lays the incoming intro over the outgoing outro: it lasts as many whole 8-beat bars of the intro as fit, 16 to 32 beats, and the incoming song enters so that its intro ends as the fade ends.
- A cut enters the incoming song so that the switch lands on its drop. A vinyl stop and an echo-out bring the incoming song in close to its intro end or drop.
- Far-apart tempos choose echo-out or a vinyl stop, about a quarter of transitions into a song with a drop become cuts, and a long intro chooses a blend.
- In Beatmatch mode the incoming tempo is matched from the two grids. The phase error left after the muted preroll sets the nudge, with no live analysis needed.

The live panel shows the suggested style, the out and in points, the length, both tempos and the reasons. Picking a style plans the transition again with that style. **Mix now** uses the suggested plan.

## DJ performance

`SmartDjConductor` leads a performance on both platforms; the player implements `SmartDjBooth`. It has the next 12 songs of the queue analyzed (4 on mobile data) and also considers songs up to 60 places ahead that were analyzed before. When fewer than four songs follow, the session starts the radio of the current song. Every analyzed song is rated by `SmartDjPerformance.rate`:

- The best transition into it, over all pairs of an exit and an entry. Exits are section ends and every eight bars inside long sections, entries are section starts, so both songs always meet on a phrase. An exit after a peak scores high, one right before the chorus low, unless the build-up runs into the drop of the next song. A song plays at least 35 seconds, aims at 80 to 130 depending on its family, and leaves at least 45 seconds of the next one. The aim follows a rhythm of nine mixes (`PACE`): songs follow each other faster while the energy climbs, down to half the time, and then one gets more room.
- How well the key and the tempo fit. Matched blends stay within 6 % of the tempo the playing song will have by then.
- The energy curve of the set, which climbs over four songs and then takes a breather.
- Less for a repeated artist and for songs further back in the queue, more for songs that lost before.

The winner moves to the next place in the queue. The choice is final 15 seconds before its mix. A song the user moves to the next place stays there, and a seek past the planned moment plans again. Each pair of songs draws a fixed bit of luck per session, so the plan does not change while it is watched but differs between sessions.

Blends of a performance hand over at one moment (`SmartDjSwap`), the first beat of a phrase: until then the outgoing song keeps its bass and mids and the incoming one only adds its highs, afterwards the other way round. Two basslines or two voices therefore never play together, whether or not the analysis noticed them. An effect seldom comes back within three mixes.

A performance remembers its last moves so it does not repeat itself. Each recent song that came in with a chorus makes the next chorus entry less attractive, so others enter at a verse or a build-up. The same goes for build-ups that run into the next drop, for loops, for runs of blends, and for rewinds, which stay away for six mixes. Where the outgoing song would calm down after its peak, a build-up of the incoming one is preferred, because it rises towards its own peak. Songs whose tempos lie too far apart may meet in a cut, which costs little only when it lands on a chorus.

In 2000 simulated mixes of made-up songs, 47 to 57 % of the songs entered at a peak (80 % for hip-hop, whose songs open with one), the median song played 83 to 92 seconds, and no mix fell short of the 35 and 45 seconds above.

**Mix now** takes one of the next bars and the best entry from there.

### The set

`SmartDjSetPlan` holds the mood and the length the user picks before a performance; both can change while it runs. With a mood, a song is rated by how close its energy is to the one the mood wants at that point (`energyAt`), instead of by the step from the song before. **Journey** without a length keeps the waves described above. **Party** also shortens how long songs play, **Chill** lengthens it and avoids cuts, rewinds and vinyl stops. The conductor counts the music that was heard, so pauses do not use up the set. The last song starts when at most two minutes are left, plays to its end, and the session stops while it plays. Open wishes can stretch the set by ten minutes.

`SmartDj.program` lists what comes next: the settled choice and a forecast of three more songs, made by running the rating ahead from each predicted mix. The forecast looks at 14 analyzed songs and is made again only when something it depends on changes.

A `SmartDjWish` is a song that has to play. It joins the queue behind the next song, is analyzed before the others, and gets a bonus that grows with every mix. A song that cannot be analyzed plays next once another mix has passed. Taking a wished song out of the queue drops the wish.

`SmartDj.setLog` records each song with the mix that led out of it. **Keep this set** stores that in the `smartDjSavedSets` setting, which backups carry, up to 30 sets. `SmartDjMixPlan` is part of this format: rename or remove none of its fields, defaults or enum entries. Playing a set again uses the stored mixes as long as both songs play the same recording, and plans a new one where the moment was missed or a song was skipped.

### Party mode

`SmartDjParty` starts a `RemoteApiServer` on a free port of the local network while a performance runs, and shows its address as a QR code (`QrMatrix`, versions 1 to 6). It is separate from the remote API and needs neither its setting nor its tokens. The address holds a random 80-bit token that ends with the party; anything else is answered with 404, and clients outside private networks with 403. The page (`composeResources/files/smart_dj_party.html`) loads no scripts or styles from elsewhere and gets its texts from the string resources in the host's language.

Guests search and ask for songs, which become wishes with their name. They can only ask for songs that a search of this party returned, so a request cannot carry its own data. A device may have three songs waiting and search 20 times a minute, and 30 songs can wait in all. The connection is plain HTTP, so everyone in the same network could read the requests. It does not work through a VPN that takes over all traffic, in guest networks that separate their devices, or with a firewall that blocks the app.

## Timing

A session checks every 50 ms whether the next mix is due, also with the screen off. The incoming song starts muted up to 2.5 seconds ahead of the fade (1 second for **Mix now**), or later when its cue is closer to its start, so its first beats are not lost. A song that enters in its middle is brought there another 4 seconds earlier (3 on desktop), because it may have to load from that place first; if it still comes late, the fade moves to the beat at which the song reaches its cue. The planner compares where it is with where it has to be when the fade starts, and corrects the difference with up to 10 % speed while nobody hears it. If a seek or a late analysis passed the planned moment, the mix waits for the last beat from which the fade still fits.

Android renders audio up to 750 ms before it is heard. `setSmartDjFade` therefore publishes the progress together with the song position it belongs to, negative before the fade starts. `PcmCrossfade` and the decks work out the progress of each block from its own place in the song, so volumes, filters, echo and effects meet at the same moment. Players with separate audio sessions use player volume for the fade. The crossfader is applied to newly rendered audio, so on a shared session it is heard with that delay.

On Android, a tempo change flushes the audio processors without moving the song. The deck recognizes this by the position and keeps its effects and its analysis; only a seek or a new song resets them.

A mix needs the next song prepared on its own player. Ordinary playback tries that once per song; during a session `retrySmartDjPreload` tries again after two seconds, then in growing steps of up to 30. The first try can fail while the network changes, when a mix was given up, or right after the session starts on a phone that offloads audio: the player refuses a second player until the song has moved from the audio chip to the processor. The live panel says when the next song is still being prepared, and when something else keeps the device from mixing.

## Desktop playback

`DesktopSmartDj` runs the sessions on the desktop. `DesktopQueueTransitions` still prepares and promotes the next song, about 14 seconds before the mix, and hands the transition itself to it.

Both songs play on their own output line. A `SmartDjDeckCue` tells each deck where the fade lies in its own song, and the deck works out the volume, filters and effects of every 5 ms of audio from there. Once the two songs are lined up, everything else meets by itself, however much audio waits in the outputs.

To line them up, the incoming song starts silently 2.8 seconds ahead. When an output begins to play is not known in advance, so `lineUp` reads both positions 40 times at irregular intervals and moves the incoming song by the difference, until it is below 1.5 ms. Positions advance in steps of up to 10 ms on Windows; between two steps they are only ever behind, so the most advanced readings count. A song that enters with its first notes has silence in front of it. After a pause during the mix the distance is measured again and closed in one short crossfade. If the next song does not play in time, the mix is given up and planned again.

`SmartDjStretch` matches the tempo. FFmpeg's `atempo` moves attacks by up to 20 ms, which is heard as a double hit when two drum patterns overlap. `SmartDjStretch` copies the audio as it is and skips or repeats about 8 ms at a quiet, similar spot now and then, so attacks stay intact. After the mix the deck returns to the song's own tempo at 0.1 % per second and to its own level over ten seconds. The user's playback speed and pitch still go through `atempo`, so beats line up less exactly at other speeds.

The incoming song becomes the current one at the handover, not at the end of the fade. Skipping silence is off during a session, because it would move the beats. Smart DJ does not mix while casting, in a Listen Together room, on another device, with repeat one, or when playback stops after the current song.

## Starting a session

The Smart DJ screen has a song search. Picking a result starts a session with recommendations that follow that song, as **Start from this song** does for the song that is playing.

## Genres, keys and refinements

`SmartDjSongAnalyzer` also measures a song's key, vocal sections, bass share, onset density and tempo stability. `SmartDjKeyDetector` picks the best Krumhansl-Kessler key for the song's chroma; keys are compared on the Camelot wheel. A minor key can be reported as its relative major, which is next to it on the wheel. Vocals are guessed from the mid band (300 Hz..3.4 kHz): its share of the song and how much it flickers within each second, against the song's medians. Tempo stability is the share of the song that keeps to its beat grid.

`SmartDjGenre.classify` guesses a family from those features. It is a mixing hint, not a catalogue label:

| Family | Guess | Rules |
| --- | --- | --- |
| Electronic | Heavy bass and a low hit on at least 85 % of the beats, or a steady 115..152 BPM with sparse onsets and an intro or outro of at least 20 seconds | Blends of 16 to 64 beats from the incoming intro, phrase alignment, build-up loop, 32-beat filter sweeps for trance-like songs |
| Hip-hop | Bass share of 0.45 or more below 105 BPM, or half-time 130..175, without a low hit on every beat | 8 to 16 beats, blends and cuts, echo-outs, rewinds only between two hip-hop songs, early bass swap so 808s never overlap, optional chorus entry |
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
- **Hold to play** repeats the last four beats (loop) or the last quarter of a beat (stutter), or adds a siren or an air horn. The repeats come from what was just played and cover whole beats while the song runs on underneath, so the beat stays in place when they start and end (`SmartDjPads`). On Android they are heard with the delay described under [Timing](#timing).
- The filter slider closes a low-pass to the left and raises a high-pass to the right. Releasing it near the middle turns it off.

The echo of a transition repeats every three quarters of a beat. The decks apply the filter and the echo to every player, so they keep working through a transition.

## Verification

Checked outside the app, on 21 recordings, three of them with known beats, and 8 synthetic songs:

- Beats of songs with a steady tempo are within 1.1 ms (95th percentile), and the first beat of the bar was right in all 11 songs with known bars. A synthetic song with a drifting tempo stays within 17 ms. Section borders of the synthetic songs were found with a precision of 0.88 and a recall of 0.98.
- `SmartDjStretch` keeps attacks within 11 ms up to 6 % and within 6 ms at 1 %, and doubled or lost none.
- The desktop player mixed real files on a simulated sound card that reports its position in 10 ms steps. The two songs met within 2 ms, or 4 ms with a matched tempo, as measured on the recorded output. That held for Vorbis and Opus files, from Opus into AAC, and after pausing. The same song had its beats at the same places in all three formats, to 1 ms. Skipping, seeking, stopping the session, moving the crossfader and a song that ends during its fade were run through as well.

The set functions were run against a simulated player with 120 made-up songs: ten sets of about an hour followed their mood and, where they had a length of 60 minutes, ended after 61 to 67. Every wish was played, and a stored set repeated all 11 of its mixes. The loop and stutter repeated without a click and left the song unchanged afterwards. The QR codes were read back with ZXing, and the party server was called over HTTP.

Not checked: how any of it sounds, the party page on real phones, real sound cards and Bluetooth, the accuracy and the CPU use on phones, and vocal detection on real songs.

## Smart lists

The Smart DJ screen builds playlists from the songs Smart DJ analyzed. `SmartDjSmartLists.build` filters `SmartDj.Profiles` by tempo (half and double time count, so a 160 BPM range also takes 80 BPM songs), genre family, energy and key, takes the 100 most recently analyzed matches and orders them with `orderForFlow`. Energy is relative: the analyzed songs are split into quiet, medium and loud thirds by their typical loudness, and energy is not filtered below nine songs. Ready-made lists are running (150–180 BPM, loud), workout (120–150 BPM, loud), party (115–132 BPM, electronic, pop or hip-hop), focus (60–110 BPM, quiet), chill (chill or free-tempo families, quiet) and songs in a key next to the playing song's on the Camelot wheel. A custom list takes a tempo range and genre families. Each list plays as a finite queue, with or without Smart DJ mixing it. Song details come from the local database, so songs missing from it are left out.

With **Analyze every song** on (the default), songs played outside a Smart DJ session are mapped too, so the lists grow from everyday listening. Mapping completes the song's download, so a skipped song uses a little more data; desktop waits 20 seconds before it starts. Songs that already have a profile are not mapped again outside a session.
