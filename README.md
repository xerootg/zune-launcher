# gemstone

gemstone is an Android home screen that behaves like a Zune HD: a black screen, a list of very large
lowercase words, and motion that carries you from one screen to the next. Written in Kotlin
with Jetpack Compose. Licensed under the GNU GPL v3.

## What works

- **Home**: the main menu, with the quick list (what is playing, pins and history) shrunk at
  the left edge. Swipe right or tap it to bring it forward. What is playing shows there as its
  cover under "playing" or "paused"; a tap opens now playing. The round play button in the strip
  beside "music" plays or pauses what is queued, or with nothing queued plays the whole library
  in a shuffled order; with no music anywhere it is greyed and the line under "music" says so.
  Without music access the line asks for it, and the button opens the music page to allow it.
  Pull the menu down to open notifications.
  The quick list's parts (earbuds, playing, new, pins, history and today) each have a heading;
  tapping it folds the part down to the heading, with how many it holds, or opens it again.
  Settings, home sections, puts the parts in any order with move up and move down (hold a part),
  folds or opens each with a tap, and chooses how "new" shows notifications. Until changed, the
  parts stand in that order, all open. Earbuds, playing, new, history and today show only while
  they hold something. Today lists the next three events still ahead today (all-day ones first),
  each opening in the calendar app (it needs calendar access), then the first three Vikunja tasks
  due today or overdue, each opening the calendar page; the folded count counts both.
  The phone's home button, pressed while the launcher is in front, goes back to the menu from
  any screen; on the menu it opens now playing while music or spoken word is queued, so
  pressing it again and again flips between the two. Coming back from another app lands on
  the menu, except on a form (a sign-in, an action or place editor, an app's new name, the
  feeds' address, a backup passphrase): that stays as it was left, with what was typed, so an
  address or a token can be copied from another app. A typed token, password or passphrase is
  held in memory only and is gone if the phone closes the launcher meanwhile.
- **Apps**: every launchable app across profiles, grouped by letter. Drag along the index on
  the right edge to run through the alphabet, tap a letter marker for the letter picker (its first tile, "back", closes it), type
  in the search row to filter, long-press for pin, rename, hide, app info and uninstall.
  A new name is the launcher's own label for the app, kept per app and profile and used
  wherever the launcher shows it; saving an empty name gives back the app's own, and
  uninstalling the app forgets it. A hidden app leaves the apps list, search and history
  but stays installed, keeps its notifications and stays pinned if it was; typing its whole name in search still finds it, greyed, and settings, hidden apps,
  lists them to show again. The launcher and the phone's settings cannot be hidden. While the
  launcher is the home app, the menu also lists the app's own shortcuts, which start with a
  tap and pin to home from a further hold; a pinned shortcut the app stops offering stays,
  greyed, until removed. An app that offers conversations (a chat, a direct message, a channel
  it lists as you use them) has "conversations" in its menu: every one it offers now, the most
  recent first, each with its own picture, opening on a tap and pinned to home from a hold like
  any shortcut. Android hands a home app no person behind a conversation from Android 10 on, so
  a conversation shows on a contact's page only where the app tied it to the contact's own
  entry where a home app can read it; a name is never taken as a match.
- **Conversation links**: a Discord DM or channel, a Signal, Telegram or WhatsApp chat pinned by
  its link, for apps that do not reliably offer their conversations as shortcuts. Paste the link
  and name it in settings, conversations, from "add a conversation link" in one of those apps'
  hold menus or its conversations page, or share text holding the link to the launcher ("pin this
  conversation" in the share sheet), which starts the form with it. The form takes Discord's
  discord.com/channels/@me/… and discord.com/channels/<server>/<channel> links (canary, ptb and
  discord:// forms too), signal.me/#p/+number and signal.me/#eu/ username links, t.me/username and
  tg://resolve links and wa.me/number links, says which app will open it or why it is not one,
  and needs a name. Saved, it goes on home as "ana · discord" with the app's icon on the name's
  initial, and among that app's conversations, where a hold pins it again, edits or removes it.
  A tap opens the conversation in the installed app itself, trying the app's own link forms
  before handing the plain link to whichever app takes it. A pin whose app is uninstalled, or whose
  link is no longer saved, stays greyed, saying which, until removed; one whose app is turned off
  opens once it is on again. Links name people and servers, so they are kept sealed like the
  automation links, and go in the settings export. To copy a Discord conversation's link, hold the
  DM or channel and choose Copy Link (or, with Developer Mode on in Discord's advanced settings,
  Copy Channel ID and put it after discord.com/channels/@me/ or the server's id).
- **Notifications**: with notification access allowed, each app's row carries its own newest
  notification, and apps with something new are listed first on the quick list. Tapping
  opens the notification; long-press can clear them. Settings, home sections, can group them
  by app instead: under "new" each app shows once with how many notifications it has, its row
  opening the app, and the chevron beside it opens out all of them, newest first, each opening
  its notification. What is opened out folds again once the app's notifications are cleared.
- **Contacts**: all and favorites as a twist list. A contact opens to call, text and email
  rows. Calling opens the dialer with the number filled in; it never dials by itself. Under
  them come the ways messaging apps reach the person: each chat or call an installed app (Signal,
  WhatsApp, Telegram and the like) added to the contact, in the app's own words with its icon,
  opening in that app on a tap as the phone's contacts app would, and, where an app tied one of
  its conversations to the contact's own entry, that conversation. A call an app starts only for
  apps allowed to place calls (Signal's and Telegram's) stays greyed, saying so: the launcher
  never may, and is not offered for pinning. Holding one pins it to home, named for the person and the app ("ana · signal") with
  the app's icon on the person's initial, opening straight into that chat or call. The pin keeps
  the contact's lookup key, the row's kind, the app and the row's words, never the row's number,
  so it finds the row again on another phone after an import, and the contact's page still knows
  it as pinned after the contact is joined or the row reworded. A contact, app or row that is gone
  leaves the pin greyed, saying which, until removed; an app turned off, or contacts access
  withdrawn, greys it until that is undone, a tap on the latter asking for access again. Nothing about a contact is logged.
- **Music**: the phone's own music as a twist page of artists, albums, songs and genres, with
  pages for each artist, album and genre. An artist's page is a twist of their albums, songs,
  biography, pictures and related artists, with their picture dim behind it; the last three
  come from a server that knows them, and a related artist in your library opens their own page.
  Where the artist's own source knows nothing of them (the phone's own music never does), a
  catalogue switched on in the marketplace that knows the artist by name fills those sections
  in, with a line naming it; pictures from both show together, two across, each numbered. Under
  your own albums and songs, the catalogue's name heads its albums and best-known songs of the
  artist that you do not have, a few at first and the rest under the expand button; they open
  and play as in the marketplace. Nobody knowing the artist leaves each section greyed, saying
  what would fill it.
  Over an artist's albums and songs stand mix, play and add: mix starts a mix of the artist (see
  YouTube Music below). Tapping a song plays that list from it; long-press
  for play next, add to queue, start a mix from this song, like and dislike. While something is queued, home shows it under "music" and
  at the top of the quick list.
- **Now playing**: the artist's picture dim behind the page where their server has one (or, failing
  that, a switched-on catalogue that knows them), the artist's name (a long one takes a second
  line, and what still does not fit scrolls sideways) right above the album's, cover, progress
  line (drag it to seek), the next few songs, shuffle,
  repeat and a heart for the song's rating: each tap steps from no rating to liked, to
  disliked, and back; a rating that cannot be saved says so in one line and the heart goes
  back to what was last saved. One set while the phone is offline or the server cannot be
  reached stays as set, says it will be sent once back, waits on the phone (through restarts)
  and is sent once when the network returns. A song that cannot be rated (its server signed out, say) shows
  the heart greyed with a line saying why. Tap the cover for the transport: play or pause, previous and next, and the phone's
  media volume up and down; it closes on back, on a tap beside it, or by itself after a few
  seconds untouched. Swipe or flick the cover to skip (at the end of the queue it gives a little and
  comes back), tap the title for the song list, where
  long-press moves a song, takes it out of the queue or starts a mix from it. By default previous, play or pause
  and next also stand in a row above shuffle and repeat; settings can leave them to the cover
  tap alone. On a tall phone the controls sit at the foot of the screen.
- **Internet**: opens the phone's default web browser where it was left. Change the default in
  the phone's settings and the launcher follows it the next time it comes to the front. With no
  browser installed the entry stays, greyed, and says so.
- **Navigation**: "open maps" opens the phone's default maps app where it was left (with several
  and no default, the system's chooser). "navigation apps" chooses the apps the places offer:
  every installed app that takes a map address, switched on or off, plus any other app added
  from "add an app" there; until the first change the default maps app is the one on. Below
  it, your saved places, each with its name and address. Each chosen app offers its own ways:
  Google Maps walks, takes transit or drives (walking and driving start guidance at once,
  transit opens the plan), Waze drives, any other app that takes a map address shows the place,
  and an app that cannot be handed a place just opens. A tap on a place takes its default way;
  hold a place for every way ("walk with Maps", "open OneBusAway" and so on), "default: …" to
  choose the way a tap takes, and edit, move up or down, pin to home (where a tap takes the
  default way too) or remove. A new place starts with the last default chosen; a place with
  no default of its own drives with the first app when it can, else takes that app's way.
  "pin or add a way" in the hold menu (and the list of ways on a saved place's edit page) pins
  any one way to home or adds it to the navigation page above the places, beside the default:
  shown as "work · transit" or "home · onebusaway" with the app's icon on the place's initial,
  it opens straight into that app and mode. Each place and way is its own pin. A pin whose place
  is removed or whose app is uninstalled stays, greyed, saying which, until removed; a way added
  to the navigation page goes with its place. "add a place"
  takes a name and an address or a latitude and longitude, kept as typed: nothing is looked up.
  On an empty list "home" and "work" are offered as names. Places are kept with the launcher's
  other settings on the phone, and go wherever the phone's backup takes those; the launcher asks
  for no location permission, never reads where the phone is, and hands a place only to the app
  picked, on a tap. With no app to go with the rows stay, greyed, and say why.
- **Automation**: the actions you chose, ready to use, as a twist with one section for each kind
  that has any (scenes, locks, web hooks, tasker, app shortcuts, links), each in your order.
  Choosing and setting up are in settings, automation: the Home Assistant server (signed in
  with its address and a long-lived access token made on your Home Assistant profile page, under
  security, and optionally a second address on the home network with the home Wi-Fi names it is
  tried on; it is the same account media sources lists, so there is only ever one), "choose scenes" and "choose locks", which
  switch each one the server reports on or off and, holding one that is on, move it, and the web
  hooks, which are added, edited, moved and removed there. With nothing chosen yet the
  automation page holds one row that opens settings, automation. Holding an action on the page
  offers pin to home and "open in settings", which opens where it was chosen or written. The
  choice is kept for the server's address: signing out
  and back in to the same server finds it again, and signing in to a different one starts anew
  (and takes the old server's pins off home). A scene
  runs on a tap and its row says "done", or why not, in one line. A lock shows its state in
  words (locked, unlocked, locking, unlocking, jammed, unavailable), read when the page opens,
  after any action and every few seconds while the page is in front, never in the background.
  The page shows its scenes and locks at once from what the server last reported, kept on the
  phone outside backups, so it never waits on the network and works with none. While the server
  cannot be read, and while the last read is more than a few seconds old (the page just opened,
  or the launcher back in front), a lock row shows the state last read marked "last known" with
  how long ago, and the line above the rows says why; it can still be used, since every action
  reads the lock first and is not sent when the lock no longer stands as the row said. Locking is one tap. Unlocking is never one tap:
  the tap opens a confirmation that names the door, and the door unlocks only once you press and
  hold the unlock control for a full second of real time while it fills (the system's animation
  speed, even animations turned off, does not shorten it); letting go sooner does nothing. A lock
  that wants a code asks for it in that confirmation each time, to lock as well as to unlock,
  and never keeps it. After an action the row shows locking or unlocking until the server
  reports where the lock settled; a failure says so and the row shows only what the server
  reports. A web hook is a request you define: a name, an address (http or https), GET or POST,
  a body, extra headers, and plain (one tap) or guarded (the confirmation and hold). Firing it
  says "done" with the answer's status, or why not; the answer's body is neither shown nor kept.
  Its address is listed with everything after the host hidden, and the whole hook is kept
  sealed on the phone; the body and headers are typed with nothing corrected or learned by the
  keyboard. If the sealed hooks cannot be read, settings says so and writes nothing over them
  until you choose to read them again or start a new list. Removing a hook asks once more. Redirects
  are followed only on the same host and port, or from plain http to https on the same host, and
  never from https to http. A scene or a plain web hook can be pinned to home and fires from
  there; a pinned lock or guarded hook only opens the page at it. Every action is sent exactly
  once per tap or completed hold, each on a fresh connection: nothing is ever retried or sent
  again (not even when a server answers "try again"). A failure before the request left says
  the server cannot be reached; a timeout or a connection dropped after it left says the action
  may or may not have arrived. Every action and web hook ends in "done" or a one-line failure
  within about eight seconds, both addresses and any redirects together; with no network at all
  it is not tried and says so at once. An action fired on the page that fails opens a menu with
  the reason, "try again" (through the same tap rule, a guarded one through its confirmation
  again) and, for Home Assistant, "open home assistant app", which a lock row's hold menu also
  always offers. Nothing else in the launcher can fire an action.
  With a home network address, Home Assistant is tried there first (given a second and a half to
  connect), then at the outside address; whichever answered last on the same networks goes first
  next time, and after both failed, reads ask both at once. With home Wi-Fi names given and
  location access allowed (Android reads a Wi-Fi name only with it), the home address is tried
  only on those networks, matched whatever their case; "use this wi-fi" in the form adds the
  network the phone is on, spelled as the phone reads it. A VPN running over the Wi-Fi is never
  taken for the Wi-Fi itself. On a Wi-Fi network without internet, which is how a home whose internet
  is down looks, requests to the home address go through that Wi-Fi rather than mobile data. An
  action goes to the second address only when it surely never left the first, and once connected
  at home it is given the rest of its time, since a lock answers only after it has moved.
  Three more kinds start things on the phone itself, each added in settings, automation, as plain
  or guarded, and moved, edited and removed there like the web hooks. Tasker tasks are added by
  their name in Tasker and sent to it once per tap; Tasker takes them only with "allow external
  access" switched on in its preferences, misc, and with this launcher allowed to run its tasks,
  which settings asks for in one tap. Until then, and while Tasker is not installed or switched
  off, the tasks stay in place, greyed, with a line saying exactly what to switch on. App
  shortcuts are any shortcut an app offers (such as a saved session or a conversation), picked
  from every app's list and named. A chosen shortcut is pinned like one on home, so it keeps
  working after the app stops listing it among its recent ones; one the app withdraws or disables
  stays, greyed, saying so, and like the hold menus' shortcuts they open only while this launcher
  is the home app. Links are a name and an address with any scheme an installed app opens, such
  as an app's own link; firing opens it in that app, or says in one line that no app does. A
  link's address is kept sealed, typed on a keyboard that learns nothing from it, and listed with
  everything after its scheme and host hidden. Tasker tasks and app shortcuts are kept sealed the same way.
- **Videos**: the phone's own videos by name, each with its picture and length. Tapping one
  plays the list from it in the player. On Android 14 and later you can share only the videos
  you pick; the page then says so and lets you pick again. Once a Jellyfin server is signed in,
  the page becomes a twist of films, television and the phone's videos. A film or an episode
  opens to its page: play from where it was left off, play from the start, how long it runs or
  how far you got, and what it is about, as the server tells it. The small play button on a
  film's or an episode's picture plays it at once (hold the row to play from the start); a show
  opens to its seasons, and a season to its episodes, each with its picture.
  When YouTube videos is switched on in settings, youtube, the twist adds subscriptions (your
  subscription feed, newest first, pulled down to refresh), channels (your subscription list,
  each channel opening to its uploads) and search (video search, working signed in or out) after
  the phone's videos. Subscriptions and channels use the same optional Google sign-in as YouTube
  Music, over YouTube's unofficial web interface, sent only to `www.youtube.com` over https and
  never along a redirect; tapping any YouTube video opens it in YouTube (or the browser) rather
  than playing it in the launcher's own player, and holding a video offers opening its channel.
- **Pictures**: the owner's Immich library, after videos on home. With no Immich server the page
  is one row that leads to adding one. Signed in, it is a twist of albums and timeline: the
  albums by name, and the timeline's months, newest first, each a tile two across with a picture
  cropped under a light wash, how many it holds large in its corner and its name low down. Holding
  a tile lights it and offers a slideshow of it. A tile opens that album's or month's own grid,
  read a month at a time as it nears its end, each tile a picture alone or a video with a play
  mark; holding one offers share. A picture opens the viewer: the whole picture on the screen,
  the next and previous a sideways swipe away, pinch or double tap to zoom (the screen-sized
  preview first, the full-size picture only once zoomed in), and a tap for the controls: back,
  the slideshow's play and pause (five seconds a picture, a crossfade between them, passing over
  videos and going round again; zooming stops it, and the screen stays on while it plays) and
  share. A video shows its picture with a play button that plays it in the video player. Share
  downloads the original into the app's cache and hands it to Android's share sheet, readable by
  the app picked there only; nothing goes anywhere until the owner picks one, and shared files
  are removed after a day, or once ten newer ones are there. Videos are not shared. Using a
  picture as the background, and uploading, are not built. A server that cannot be read says so
  in one line, and tapping it asks again.
- **Video player**: the picture fitted to the screen, turned to landscape if you turn the
  phone. A tap shows or hides the controls (back, previous, play or pause, next, a button that
  makes the picture fill the screen or fit it again, and a line you drag to move through the
  video); they hide by themselves while a video plays. Turned, they spread across the whole
  width; upright, they keep their full size on a narrower layout. The
  screen stays on while playing and the system bars hide. Video never plays on in the
  background: leaving the player or the launcher pauses it, and whatever music was queued
  comes back, paused where you left it.
- **Messaging**: one place for the apps you message with, built only from what Android gives
  a home screen: the list of apps and, with notification access, the notifications they post.
  It is not a merged messaging client and keeps no history. The page has two sections. "new"
  lists the conversations your chosen apps have notifications up for, newest first: who, the
  newest message and which app. Once you have chosen apps, their ordinary notifications count
  too, one entry each, named by the notification's title, so an app that never marks its
  notifications as messages, such as an assistant, still shows up. "apps" lists the chosen apps
  themselves, each with its notifications folded in, and works without notification access. A
  "choose apps" row switches any installed app on or off; until you choose, the phone's default
  text-message app and any app seen posting a message are suggested, and only their message
  notifications are listed. Home says under "messaging", in words, how
  many conversations are new. A conversation shows the recent messages its notification
  carries, opens in its app, offers mark as read when the app does, and, only when the app put
  a reply action on its notification, a box to reply in. Send hands the typed words to that
  action once, on your tap and never otherwise; what you see after that is whatever the app's
  own notification shows. Nothing about messages is written to storage or to the log.
- **Email**: after messaging on home, one row for each mail account across the owner's mail apps,
  grouped by app (Gmail, K-9 Mail, Thunderbird, Proton Mail, and any other app that writes mail),
  each with how much is new. Counts come from the mail notifications up now, with notification
  access, so each says "new since cleared": it is what the app is notifying about, not the
  inbox's unread count. Home says under "email", in words, how many are new. A tap opens that
  account's inbox as closely as its app allows, and holding a row offers "write from" it, rename,
  hide, move up or down within its app, remove and app info. Accounts the notifications name
  (the address above the title in Gmail and Proton Mail, the account's name in K-9 and
  Thunderbird) join by themselves; "find google accounts" picks one of the phone's Google
  accounts from the system's list (only the one picked becomes visible to the launcher); "add
  from k-9 mail" and "add from thunderbird" pick an account in that app's own shortcut list,
  while the launcher is the home app, which lets the launcher open that account's inbox and write
  from it; "add an account" takes an app, the account as it names it and a name to show. A
  removed account is not found again by itself. What each app allows, said on the row in one line
  where it falls short: K-9 Mail and Thunderbird open and write from an account added from their
  shortcut list; Gmail opens an account only where it lists its own shortcut for it, otherwise on
  its last account, and always picks the sender itself; Proton Mail opens and writes from the
  account it has open. A contact's email row, held, offers "write from" each account, the address
  filled in. The launcher only opens the app's compose screen; it never sends. Accounts are kept as
  names and addresses with the other settings and go in the export; no subject, sender or text of
  any mail is read into storage or the log.
- **Calendar**: after email on home. The phone's own calendar, so every account the phone
  syncs (Google Calendar's included) shows here without signing in to anything; only calendars
  set to show in the calendar app are read, each event marked with its calendar's colour. A twist
  of four sections. "day" shows one day: its date (a tap goes back to today), previous day, new
  event and next day buttons, the all-day events, then the timed ones in order with a "now" line
  among today's, and the tasks due that day under them (today's include the overdue ones).
  "agenda" lists what is still to come, day by day, reading further ahead as it scrolls, up to a
  year. "to-do" lists your open Vikunja tasks from every project that is not archived, grouped
  overdue, today, each later day, then no due date; each row shows the task's title, its project,
  when it is due, a high priority in words, and its labels. A tap ticks a task done at
  once; if Vikunja does not take it, the tick is undone and one line says so. Every tick and new
  task is kept on the phone before it is sent (see Network), so one made while Vikunja cannot be
  reached stays as made, waits (through restarts) and is sent when the network returns. One sent
  with no answer is checked first: a tick by reading the task, a new task by looking for it on the
  server, so it is made once. A new task Vikunja turns down, or one with no project to go to,
  stays in the list with its title and a line saying why until you choose a project or sign in
  again; ticking it lets it go. A ticked task stays,
  dimmed, until you leave the page, so a second tap takes the tick back. Holding a task opens its
  Vikunja page in the browser. Above the list, a box, a choice of "due today" (today's date, at
  23:59) or "no date", and add add a task to your default project in Vikunja, or the project picked in settings;
  with neither, add is greyed and says where to pick one. Pull the list down to read it again.
  Tasks are read only while the calendar or home's today part is shown, at most every two minutes
  unless pulled, never in the background; the last ones read are kept in no-backup storage, so
  they show at once and offline, with a line saying how old they are ("offline · showing what
  was saved 2 h ago", or "vikunja unreachable" when the phone is online but Vikunja does not answer). Without a Vikunja sign-in the
  to-do parts say where to sign in. Task words are shown on screen only, never written to the log
  or a notification. "lists" holds Google Keep's notes and checklists (see Google Keep below).
  Events of several days show on each
  of their days, and times follow the phone's time zone and 12 or 24-hour clock. A tap opens an
  event in the calendar app and new event opens its new-event screen: the launcher only reads
  the calendar and never changes it. Without calendar access the page has one row asking for it.
  Event titles and places are shown on screen only, never written to the log or a notification.
- **Google Keep** (optional): the calendar's "lists" section shows the owner's notes and checklists
  from Google Keep, for long-term lists. Google offers no Keep interface for personal accounts, so
  this uses the unofficial one the notes app itself uses, as open-source tools do: it can stop
  working whenever Google changes it. Settings, accounts, google keep, says so plainly before
  anything happens: the token kept reaches most of the Google account, Google may break it, sign
  out removes it from the phone, and it can be cut off at myaccount.google.com/device-activity by
  signing out the Android device that signed in that day, or by changing the Google password;
  backing out once Google's page has finished may leave that device entry behind, to be signed out
  the same way. "sign in" opens
  Google's own page for adding an account to a phone in a browser view: the launcher injects
  nothing and reads none of its fields, so the password never passes through it. Once signed in
  and agreed, only the one-time token that page leaves in a cookie is taken, the browser view's
  cookies, storage and cache are wiped, and the token is traded with Google for a master token,
  proved by asking for an access token, then sealed with the Keystore key the server sign-ins use.
  Access tokens for the notes app's scopes are made from it as needed and sealed the same way;
  neither ever reaches the log, a notification, the media session or a queued item, and Google's
  hosts trust only the system's certificates. The notes are read when the section comes into view
  and when its list is pulled down past its top, from the version last read, never in the
  background, and kept for showing between reads in the app's no-backup storage, tied to the
  account, left out of the settings export and Android's backups, and deleted on sign-out. They
  come as the notes app orders them, pinned first, then by its sort order, without archived or
  trashed ones; a tap opens a note to its words or a checklist to its lines, those to do first and
  the ticked ones dimmed below with "done" under them, indented lines under theirs while both are
  in the same group. Tapping a line ticks or unticks it at once, then reads what changed since the
  last read and builds the tick from that, so it never writes back words or fields another device
  has since changed, and sends it once, with its version, server ids and times; if it does not go
  through it is undone with one line saying so and the lists are read again. Every tick is kept on
  the phone before it is sent (see Network): one made while Google cannot be reached stays as made,
  waits (through restarts) and goes out, by the same read and build, when the network returns, and
  one sent with no answer is only sent again if the read before it finds it did not arrive.
  Offline says "offline"; Google not answering says "google keep unreachable". Nothing is ever added,
  edited, archived or deleted. Offline (with how old the lists shown are), signed out by Google,
  or a sign-in Google wants made again each show as one line; a sign-in Google turns down is deleted with everything kept for it.
  Without a sign-in the section is one row that opens the sign-in page. Note content is never
  written to the log or a notification. Reminders, labels, colours, pictures and drawings are not
  shown.
- **Podcasts**: podcasts and audiobooks as a twist of the two. Podcasts come from feeds you
  subscribe to on the phone and from an Audiobookshelf server, listed together by name;
  audiobooks come from an Audiobookshelf server, and until one is signed in that section is a
  single row that leads to signing in. The podcasts start with an "add a podcast" row: paste a
  feed's address (or the address of a podcast's web page that names its feed) and the feed is
  read once to prove it is one; the same page lists every subscription, says which feeds could
  not be read last time and why, and offers unsubscribe on a tap or hold. Feeds are read again
  when the page opens (those not read in the last quarter hour) and when a list is pulled down
  past its top (all of them), never on a timer; a feed that cannot be read keeps the episodes it
  had. Episodes play straight from the feed's files and carry on from where they were left. A
  podcast opens to
  its episodes, newest first, with a play button that plays the ones not yet heard to the end,
  newest first, passing over those already heard; an episode opens to play it from where it was
  left or from the start, when it came out, how far you had got when the server was last asked
  (up to a few minutes ago) and its notes, in paragraphs, whose web addresses open in the browser. A book opens to its narrator, the same reading of how
  far you got, and its chapters, each of which plays the book from there. Books and episodes
  start where they were left off, on this phone or any other, as the server has it at that
  moment, including each one the queue moves on to, and the server is told how far you have got
  every ten seconds while playing and whenever you pause, so its other apps carry on from the
  same place. On now playing a book or episode shows its listening speed where a song shows its
  rating, and over a queue of them shuffle and repeat are greyed, since they play in order.
  With a gpodder sync account (gpodder.net, or a self-hosted server with the same API), the
  subscriptions and where each episode was left are kept in step with other podcast apps: when
  the page opens or is pulled, shortly after any change here, and when the app comes back after a
  while. Changes made while the server cannot be reached are kept and sent on the next try.
  Episodes and books can be kept on the phone (see offline listening); reading feeds in the
  background is not built.
- **Marketplace**: a place to discover music and apps, fed by catalogues. Its front page has
  music, apps and a box to search in, resting on the bottom edge of the screen. Music is a twist of new releases (a grid of covers), picks
  (wide tiles), playlists (a grid of covers, where some catalogue has them) and charts: top
  albums and top songs, each with a list of genres to narrow it to one. Albums and songs have
  pages of their own with play and add to queue; a song's artist opens their library page.
  Search finds albums, artists and songs. Where several catalogues offer the same shelf, each
  shows under its own name, one after another; each reads on a page at a time under a button,
  and one that cannot answer says why in one line. The first catalogue is your signed-in
  Subsonic-compatible servers: new releases are the albums added last, picks a random handful,
  top albums the most played, and their genres and search; their API keeps no chart of songs
  across the library, so top songs say they are not offered. Playing from here is playing from
  the library. Nothing is bought: there is no cart and no prices.
- **YouTube Music in the marketplace** (off by default): settings, youtube music, turns it on,
  on a page that says plainly what it is. YouTube Music offers no public interface for other
  players, so this uses the unofficial one its web client uses, as several open-source players
  do: it can stop working whenever the service changes, and using it is outside the service's
  terms. While it is off it does not exist, and nothing is ever asked of the service. On, it is
  used anonymously (no account, no cookies): new releases are its new albums, picks the albums
  and playlists on the first shelf of its home page, playlists (a section of their own) the
  playlists on its other home shelves, top songs its charts for the phone's country, and the
  genres of top albums its moods and genres, each listing the albums and playlists on its page
  (top songs lists no genres from it, as it has no songs by genre to show); search finds its
  songs, albums, artists and playlists. Albums and playlists open as album pages that play or
  queue them whole. A song's stream is found only as it starts to play, inside the player, with
  NewPipe Extractor, and kept in memory only until shortly before it runs out; a song that
  cannot be played right now says so in one line on now playing and the queue moves on to the
  next. When the service's answers stop looking as expected, its part of each shelf says it
  needs an update rather than showing an error. Switching it off while one of its songs plays
  stops the player, and its songs leave the queue, so none that was loading ahead goes on to
  play. While it is on it is also asked about each artist whose library page you open (and the
  artist on now playing, while that page is on screen): searched for by name, and only when
  exactly one of its artists has that name, once case, spacing, punctuation, accents and a leading "the"
  are set aside, is that artist's page read. An untagged artist ("unknown", "various artists"
  and the like) is never asked about. Never for a list of artists or in the background;
  each answer is kept in memory until the app is closed. Nothing about what is browsed or played
  is logged, and nothing is stored apart from the audio of what plays or is kept (see offline
  listening); the last few answers are kept in memory for a few minutes. Saving its playlists to your own servers is not built.
- **Mixes** (while YouTube Music is on): the artist page's mix button and "start a mix from this
  song" in every song's hold menu ask YouTube Music for its radio, the endless queue it builds from
  a song or an artist. A menu named after the song or artist opens at once while it is asked;
  closing it lets the mix go. What comes back replaces the queue and plays, and once fewer than three
  of the mix's own songs are left after the one playing (songs you put among them do not count) the
  next piece is asked for quietly and added to the end, for as long as the service has more. Taking
  some of its songs out does not end it. The mix ends when something else is played, when YouTube Music
  is switched off, or when the service has no more; nothing is asked for it after that, and a mix
  only ever starts from a tap. A song from YouTube Music seeds its own mix; one from the phone or a
  server is searched for by its title and artist, and only a song of the same title by the same
  artist, by the rule artist pages use, seeds it; an artist is found as their page finds them.
  With no sure match, an untagged artist, a service that cannot be reached or one that needs an
  update, the menu says so in one line, with "try again" where that can help. While YouTube Music
  is off, the button and the entries stay in place, greyed, saying to switch it on in settings.
  Signed in, mixes are asked for with the account, so they are your own; signed out, they are
  anyone's. With shuffle on, the next piece may come a little early or late. The mix is kept going
  only while the launcher runs: after Android closes it, the queue it put back plays to its end.
- **Signing in to YouTube Music** (optional, while it is on): its settings page offers "sign in", which first
  says plainly what it is (not an official sign-in; it keeps a session for your Google account on this phone;
  using it is outside the service's terms and carries some risk of the account being restricted; signing
  out deletes it) and only "continue" goes on. The service has no sign-in for other players, so, as
  open-source players do, you sign in to your Google account in a browser view on Google's and the service's
  own pages: the launcher never sees the password and injects nothing into those pages. Once the sign-in
  lands on the service's page, only the cookies a call is signed with are taken, proved by asking the
  account's name, sealed with the Keystore key the server sign-ins use, and the browser view's cookies,
  storage and cache are wiped, so no second copy stays; backing out keeps nothing, and if the app stops in
  the middle of a sign-in the browser view is wiped at the next start. The page then names the account. Signed in, the home page (and so picks, mixes and playlists), album and playlist pages, songs and
  started mixes are asked for with the session, sent only to the service's own host over https, never along a redirect;
  charts, new releases, genres, search and artist lookups stay anonymous. The marketplace's music twist gains
  "library": your liked songs (your "liked music" playlist, with play), playlists and saved albums (which
  open and play like any album) and followed artists (each opening your own artist of that name, greyed
  where your library has none), each under the catalogue's name. Likes and dislikes of its songs go to your
  account and are read back from your liked music playlist, always asked afresh, from any page
  that shows a song's rating and from each of its songs as it starts to play; a rating that cannot be sent
  says so in one line and the heart goes back to what the account last said, with no retry. On first sign-in,
  if the phone holds ratings of its songs, the settings page asks once whether to send them (yes, no, not
  now); nothing is sent without that yes, and only to the account it was given for. An offer left unanswered
  when the app stops is asked again when it starts; one whose ratings could not all be sent is asked again at
  the next sign-in. Sign out deletes the session from the phone, wipes the browser
  view again and drops every answer and rating from the account; switching YouTube Music off signs out too,
  after one line asking. A session the service stops accepting (a 401, or an answer made for nobody signed in) is dropped at once, the call made again
  anonymously, and settings says "signed out by the service: sign in again"; a sign-in the service no longer
  answers as expected says "this provider needs an update". The session is left out of backups and never
  reaches the log, a notification, the media session or a queued item. Google's and YouTube's hosts trust only
  the system's certificates, so an authority installed on the phone cannot read it. Editing playlists is not built.
- **Apps in the marketplace**: F-Droid's official repository is the app catalogue. The apps
  section is a twist of recently updated, newly added and categories (each category opens a
  page of its apps), and search lists the apps it finds beside music. An app's page has install
  (or open, and update when the catalogue has a newer version), its version, size, licence,
  publisher and the version on the phone, anything the catalogue warns of it (tracking,
  non-free network services and the like) in plain words, its summary and description as plain
  text, what it can reach on the phone, and its screenshots. The catalogue is kept on the phone
  as a compact copy, read again when the apps section opens and the copy was last confirmed
  current more than a day ago, or when a list is pulled down past its top. Its signed entry is
  believed only if its signature was made with the repository's certificate, whose fingerprint
  is pinned in the app; the index it names is downloaded over https and must match the entry's
  SHA-256 and size before any of it is read, as a stream, one app at a time, off the main
  thread. While a read is out, or when one failed, one line says so, and the last good copy
  stays. Installing downloads the app's file over https into the app's private cache, checks
  its SHA-256 against the verified catalogue, and only then hands it to the phone's own
  installer, which asks you every time; the file is removed afterwards. The first time, install
  leads to the system switch that lets this launcher ask the installer. How an install goes is
  one line on the page, including when the system refuses an update because the copy on the
  phone came from elsewhere.
- **Updates in the marketplace**: the apps section's last section, updates, lists every app with
  a launcher icon on the phone that the catalogue has a newer version of (same package, higher
  version code); apps without one (keyboards, plugins) are not seen. Where the
  catalogue names the key a version is signed with, it is offered only to a copy signed with that
  key; a copy signed otherwise is still listed, with one line saying it came from elsewhere and
  cannot be updated from here, and its page says the same. The corner button on a row updates
  that app, and "update all" does every one that can be updated, one after another; each goes
  through the same checked download and the phone's own installer, which asks every time.
  Saying no to one in the installer stops the rest. The list is worked out from the kept
  catalogue and the apps on the phone, never from the network, and follows both. Until the
  catalogue has been read the section says so instead of calling everything up to date, and a
  catalogue kept by an older version of the launcher gives no updates until it has been read
  again, which starts at once on an unmetered network and otherwise when the apps section or an
  app's page opens. While there are
  updates, their count shows in words under "marketplace" on home and under "apps" on the
  marketplace's front page, and nothing shows when there are none.
- **Obtainium**: Obtainium has no way for another app to read what it follows or to start its
  checks, so the launcher only hands it apps to add, with the link Obtainium offers for that; its
  own add screen opens with the address filled in. An app whose catalogue entry names a GitHub
  repository as its source has "add to obtainium" on its marketplace page and in its hold menu
  on the apps list, greyed with the reason while Obtainium is not installed.
- **Phone**: opens the dialer.
- **Earbuds**: AirPods and Beats, while a set is the connected audio device (or was within the
  last minute, so the case can be seen as it closes). The quick list then starts with a row naming
  the set and the battery of left, right and case, a part with no reading named alone and dimmed;
  tapping it opens the earbuds page. Now playing shows the lower of the two buds' batteries at the
  end of the strip at its top. The earbuds page, also under settings, shows the model, each part's
  battery and whether it is charging, whether each bud is in the ear, noise control (off, noise
  cancelling, transparency, and adaptive where the model has it; on a model with press-and-hold
  modes, a mode left out of them is greyed, as the set will not sit in it), one choice of the
  launcher's own: pause this launcher's own music when a bud comes out of the ear and play it
  again when it goes back in, off by default, then the set's keys, with a row to forget them, and
  last the set's other settings that its model takes, all on the same page, as the connection
  they need is open only while it is: whether off is among the modes, which modes pressing and holding moves
  through, noise cancelling with one bud, how much adaptive mode keeps out, lowering the volume
  while you speak, volume by what is around you, how loud the set's own sounds are, which bud's
  microphone is used, press speed, press and hold length, volume swipe and how long it waits, what
  presses do during a call, pausing when you fall asleep, and the optimised charge limit. Each
  shows what the set itself reports, and a tap on another choice sends it once. Sets never report
  three of them (whether off is among the modes, the press-and-hold modes, and how much adaptive
  mode keeps out), so for those the page shows what this phone last sent to the set, kept sealed
  with its keys: the modes otherwise noise cancelling, transparency and adaptive, the other two
  otherwise nothing marked, though they can still be tapped. Turning off out of the modes first
  takes it out of the press-and-hold modes, so pressing and holding cannot land on it. Pausing
  when a bud comes out acts only on the launcher's own player, so it never starts another app's audio, and it resumes
  only what it paused itself, only while the set is still connected, within five minutes of the
  pause, and while no other app has started playing. A row that cannot be used stays in place,
  greyed, saying why: a setting the set has not reported, one it holds back while not worn, how
  much adaptive mode keeps out outside adaptive mode. A reason many rows share, as with no set
  connected, is said once above them, and each row only greys; a screen reader still hears it on
  each row. Status comes from the broadcasts these sets
  send to every phone nearby. Their plain part steps batteries in tens and cannot tell your set
  from a neighbour's of the same model: the launcher stays with the set it first took while that
  one is heard, but if it took a neighbour's, the figures are theirs and taking their buds out can
  pause your music. The rest of each broadcast is encrypted with keys the set hands over on
  request: while the earbuds page is connected to the set the launcher asks for them, and with
  them it goes only by your own set's broadcasts, however faint, never by another set nearby,
  and shows each battery to the percent. The keys are kept only sealed, under a key in the phone's Keystore, apart from every
  other setting and out of every backup; "forget these earbuds" deletes them and the choices kept
  for the set, and the keys are asked for again the next time the page connects. With the keys
  kept, a page that hears only other sets close by for a while says so. While the earbuds page is
  connected to the set, the set also reports each battery to the percent over that connection, and
  the page shows those readings in place of the broadcast's, keys or not. It listens in the low-power mode, filtered to these
  broadcasts, only while such a set counts as connected and the launcher is on show (from started,
  so also on a display without focus, and a few
  seconds after), or pausing is on and the launcher's own music is playing; with none connected
  nothing listens. The settings and the keys use a direct Bluetooth connection, open only while the
  earbuds page is, which opens as the sets expect: the session, the requests to be told of changes,
  the setup that turns on the newer sets' features, then the request for the keys, asked once more
  if the set has not answered it a few seconds after taking the session. Android's public
  socket settings do not take the classic channel the sets use, so where they refuse it the
  launcher opens it through the platform's own hidden call, with only the Bluetooth classes let past
  the hidden-interface check; a phone that refuses both leaves one line on the page saying so, and
  the reason in the log under `EarbudsChannel`. A set that turns
  any of it down leaves one line on the page saying so. It needs the nearby devices permissions,
  asked for only from the earbuds page; on Android 12 and later the scan is declared as not used
  for location. On Android 9 to 11 it needs location access instead and location turned on, the
  system may slow a filtered scan to a crawl after half an hour, and on 10 and 11 listening from
  behind another app would also need background location, which is not asked for, so there
  pausing when a bud comes out works only with the launcher in front. The log, at debug level,
  says only why the launcher listens or not, with each input to that decision, when the scanner
  starts and stops, and the first broadcast heard (its model and whether a battery was read) under
  `EarbudsScan`, and when the keys were asked for, which came back and whether they were stored
  under `EarbudsKeys`: never an address, a key or the bytes of anything heard. The model's name is
  stored, and the keys, the choices kept and which set they belong to only sealed.
- **Media sources**: under settings, the phone itself, the podcast feeds subscribed to on it, any
  server that speaks the Subsonic API, such as Navidrome, Jellyfin servers for films and
  television, Audiobookshelf servers for audiobooks and podcasts, one gpodder sync server for
  podcast subscriptions and one Immich server for pictures (each of those two add rows stays
  greyed, saying why, while one is signed in). Add one
  with its address, user name and a password (exchanged for a
  token where the server allows it, and not kept) or an API key where the server offers them.
  The music page then lists the phone and every signed-in server together; once more than one
  has music, each row names where it comes from after its detail line. A server that cannot be
  reached, or turns the sign-in down, says so in one line over the music page. Server tracks
  play through the same player, and the server is told when a track was played to its end.
  A Jellyfin server is signed in to with a user name and password, exchanged for a token that is
  kept and the password not. Its videos play the file itself when the phone can decode it and
  the server's transcoded stream when it cannot, and the server is told when a video starts, how
  far it has got and where it stopped, so "continue watching" on its other apps is right.
  An Immich server takes its address and an API key made in Immich under account settings, API
  keys, kept sealed like the other sign-ins.
  An Audiobookshelf server takes a password, exchanged for tokens that the phone renews by itself
  and keeps sealed, or an API key made on the server. A gpodder server takes a password and a
  name for this phone; its API signs every call with the password and has no lasting token, so
  the password is kept, sealed like the others.
- **Offline listening**: every song, book and episode that plays from a server, a podcast feed or
  a catalogue is cached on the phone as it streams, so playing it again, or a connection that
  drops for a while, needs no network. The cache is held to a size chosen on settings, storage
  (500 MB to 10 GB, 2 GB to begin with), the least recently played going first. Songs, albums,
  playlists, books, episodes and podcasts can also be kept: "keep offline" in their hold menus, or
  the keep button on an album's, playlist's, book's, episode's or podcast's page (a podcast keeps
  its newest ten episodes not yet heard to the end). Kept items download in the background, by
  default only on a network that is not metered (storage can allow mobile data too); they wait
  while there is none, carry on when it comes back, survive restarts, and show their progress in
  a quiet notification once the storage page has been allowed to show it. They are never cleared
  to make room, and "remove from phone" (in the same menus, on the button, or on the storage page)
  takes them away. A kept item, or one cached to its end, plays from the phone without asking its
  source for an address, so it plays in flight mode; its song, episode and book rows (the
  marketplace's song rows too) carry a small dimmed mark. A kept book or episode played from where
  it was left still asks its server for that place when the server can be reached, which opens a
  listening session there as any play does, and its listening is reported as usual. Played from
  its start or from a chapter, or with no connection, it opens none: where it was left still
  reaches the server, the time listened does not. Opened from what is kept while offline, it
  starts from its beginning, as the place is the server's to give. Where a book or episode was
  left while its server could not be told waits on the phone and is written when the server is
  back, unless the server has heard of a later place since. While a server cannot be
  reached, or the phone has no network, its lists show them as last read, with a line saying how
  old they are, or else what is kept of it; a catalogue has no
  lists of yours, so its kept songs are found on storage. Storage shows the room the cache and
  kept items take and what is free, the two choices, "clear cache" (kept items stay) and every kept album, podcast and item with how its
  download goes, a failed one saying why in one line; a tap offers to remove it (and to try a
  failed item again).
  What happens when a source goes: removing a server's account removes what was kept from it,
  since it may be a different server next time; a server still set up but signed out or turned
  down keeps its kept items playable, as they are the owner's own files. Switching YouTube Music
  off leaves its kept songs on the phone, unplayable and listed on storage as waiting, until it is
  switched on again. Podcast feeds are always there, so an episode kept from a feed plays even
  after unsubscribing, until it is removed. The phone's own music is never cached or kept twice,
  and videos are not cached.
- **Ratings**: the phone's own songs are rated on the phone alone, and so are YouTube Music's while you are
  not signed in to it (signed in, its songs are rated on your account). A server's songs are rated
  in two of your playlists on it, "Liked" and "Disliked", made the first time they are needed
  (or your own ones of those names used); liking also stars the song there. They are read
  when the server is added and at each start, and again when the music page opens or is
  pulled down, so ratings made in other apps show up.
- **Scrobbling**: settings, scrobbling, reports the songs the launcher itself plays to a
  ListenBrainz account (or a server of your own with the same API): "playing now" as a song
  starts or plays again after a pause, and a listen once it has really been heard for half its
  length or four minutes, whichever is less (seeking ahead and pauses do not count, a song under
  thirty seconds never does, and each play of a song counts at most once, a repeat or going
  back to the start of a song that has counted being a new play). The token, copied from your ListenBrainz profile, is checked with the server as it is
  saved and then kept sealed like the servers' sign-ins. Each place audio comes from has its own
  on and off: the phone's music, each music server, each catalogue switched on, and podcasts and
  audiobooks (those two off until you turn them on); a listen already waiting when its source is
  switched off is still sent. One master choice stops all sending, waiting listens included, and
  keeps the token. Videos are never reported, nor a song whose name or artist only stands in for
  a missing one ("unknown", "[Unknown Artist]", "Various Artists"); such an album name is left
  out. Listens that cannot be sent wait on the phone, the latest thousand at most, and go out in
  order, in batches, when there is a connection while the player runs; a batch that went out
  with no answer back is not sent again, so a listen may be lost but is never counted twice, and
  sending stops there until the next try, so a server that never answers costs one batch a try
  rather than the whole queue. A server that keeps turning listens away (a wrong address on a
  server of your own) makes sending wait, with a line on the page, until the account is saved
  again or the launcher restarts. Nothing about what was played is logged.
- **Settings**: a plain list of setting names, most opening their own page: home screen, theme
  (follows the system, dark, light), accent colour (follows the system's wallpaper accent on
  Android 12 and later, or one of six fixed colours), typeface, app icons, hidden apps, now playing
  controls (always shown, or on touch), tilt (on or off), contacts access, notifications,
  earbuds, youtube (youtube music and youtube videos, on or off, with one shared optional sign-in), scrobbling, storage, automation, media sources, accounts
  (vikunja, nextcloud, google keep), backup, updates and about. A page of choices
  marks the current one by showing it at full brightness and the others dimmed; picking one
  applies it at once. Every picker in the launcher marks its choice the same way, never by colour:
  an either-or value is two plain rows, and a list where several may be on at once (messaging
  apps, navigation apps, scenes and locks) dims those that are off and says on or off under each. Home screen, contacts access and notifications have no page: one tap on
  the row opens the system's choice of home app, asks for contacts (or, once allowed or refused
  for good, opens this app's page in system settings) or opens notification access, and a line
  under each name says how it stands now, read again on coming back.
  The typeface page lets the launcher use font files you supply on your own phone instead of
  its built-in typeface; only Selawik is included with the launcher.
- **Accounts**: settings, accounts, vikunja signs in to your own Vikunja server for the calendar's
  to-do. Type the server's address and tap find how to sign in: the launcher asks the server and
  offers "sign in with" each OpenID Connect provider it lists (and, only where the server allows
  it, a user name and password). Signing in with a provider opens the provider's own page in a
  browser view, exactly as Vikunja's web pages do: the launcher injects nothing and reads no field,
  so your password never passes through it. The provider's return to Vikunja's web address is
  caught before it loads, its state checked against the random one sent, and the one-time code is
  traded with the server for a session; then the browser view's cookies and storage are wiped.
  The session is kept sealed with the Android Keystore and renewed before it runs out while the
  launcher uses it, with the refresh token on servers that issue one and by trading the JWT on
  older ones. A server that turns a renewal down (as after days unused) leaves one line asking to
  sign in again. Signed in, the page shows who you are, where new tasks go (your default project in
  Vikunja, or a project you pick) and sign out, which ends the session at the server and deletes
  the tasks kept on the phone.
  Accounts, nextcloud signs in to your own Nextcloud server, the account later Nextcloud features
  use. Type the server's address and tap sign in in the browser: the launcher starts Nextcloud's
  login flow and opens the server's own sign-in page in your browser, so whatever the server signs
  in through (its OpenID Connect provider included) works as it does on the web, and no password
  passes through the launcher. The page waits while you grant access (up to the twenty minutes the
  server keeps the sign-in open), with open the sign-in page again and stop signing in, then signs
  in by itself. The server gives an app password for this phone alone, listed as gemstone under
  devices & sessions in Nextcloud's security settings; it is kept sealed with the Android Keystore
  and never logged or shown. Signed in, the page shows your display name, the server and its
  Nextcloud version, read again each time it opens, and sign out, which deletes the app password
  at the server and on the phone. An app password the server has not yet heard deleted (signed out
  offline, or granted for a sign-in you stopped) stays listed on the page, survives the launcher
  being closed, and is asked again each time the page opens, with ask the server again and removed
  by hand. A sign-in waiting when the phone closes the launcher is picked up again, showing the
  server it is asking. A server that no longer takes the app password leaves one line asking to
  sign in again.
- **Backup**: settings, backup, exports every setting to one file and imports it again, on this
  phone or another, into this build or one with another application id. Export asks for a
  passphrase twice (at least 12 characters, with a line on how hard it is to guess), seals the
  file, then asks where to save it through the system's file picker, under the day's date. The
  file holds the server sign-ins (Immich, Home Assistant and the media servers), the YouTube
  Music session, the Google Keep master token, the Vikunja account and its session (the tasks are read again), the Nextcloud account and its app password, the ListenBrainz token and its listens waiting, every automation action and
  chosen scene and lock, saved places and navigation apps, mail accounts, pins, app names and hiding, the look,
  podcast subscriptions with the places in their episodes, ratings (which match songs only on
  the phone they were made on), what is kept offline (the audio is downloaded again), the offline
  and scrobbling choices, earbuds' keys and whether your own fonts are chosen. The key is made
  from the passphrase with Argon2id (its parameters and a random salt in the file's plain header)
  and the rest is sealed with AES-256-GCM, the header bound to it, so nothing in the file depends
  on the app, its signing key, the phone or its key store. Sign-ins are opened from the key store
  only while the file is made, and go back into the importing install's key store before
  anything is written. Import asks for the file and the passphrase, then shows one page of what
  the file would put in place, counted by area with nothing secret shown; confirming replaces
  what is set up (nothing is merged) and restarts the launcher, which writes it before anything
  reads a setting, then opens the backup page with a line saying how it went. Font files picked
  for the typeface are not in the file: when the file has them chosen, both pages say to pick
  them again, and until then the launcher draws in Selawik. Shortcuts pinned on home or chosen as
  actions are pinned again for the importing launcher once it is the home app; one an app pinned
  to home itself, such as a web page or a contact, has to be pinned again from that app, as
  Android only lets a launcher pin shortcuts an app still lists or ones it pinned itself. A wrong
  passphrase, a damaged file or one from a newer version is one line, and nothing changes. Left
  out: whether each permission was asked for, the release check, caches, the feeds' episode
  lists, the app catalogue, Google Keep's access token and notes last read, and the browser view's data. What Android grants each app on its own
  (the home app role, notification access, permissions and battery exemptions) is granted again
  to the install the file goes into. The file goes only where it is saved.

Podcasts and audiobooks stored on the phone itself are not built yet; the plan is to add them
as a further source.

## Media engine

Playback, queue and library live in `media/`; the music screens in `music/` only read from
it, and so do the video screens in `videos/`. Every place media comes from implements one small interface,
`MediaSource`: artists, the albums and tracks within an artist, album or genre, every album and
every track a page at a time, genres, films and clips and shows a page at a time, a show's
seasons and a season's episodes, audiobooks and podcasts a page at a time, one book as it is
now, a podcast's episodes and a book's chapters, where a book or episode was left, what it
knows of an artist (biography, pictures and related artists, or that it knows nothing of the
kind), which kinds of thing it lists at all (its shelves), a request to read again what it
keeps of one kind (for a page opening or being pulled down), plus whether access is granted
(and if not, why: signed out, wrong sign-in, unreachable, untrusted certificate, or a server
error), a revision number that goes up when the content changes, and ratings: whether a track
can be rated and if not why, every track's rating as a flow screens watch, setting one, and
reading them again. Each source keeps them its own way. Every item carries a `MediaId` of
source, kind and key, so the same album number from two sources never collides, and tracks and
videos carry a playable URI and an artwork reference as plain strings.

A server's real stream and cover addresses carry its sign-in, so its items carry a late
address instead (`zunemedia:` and the item's id, `zuneart:` and the source's cover key). The
playback service asks the source for the real address only at the moment it loads, and the
artwork loader does the same for covers and artists' pictures: queued items, the media session and the notification
never hold a token. Where a server decides only at that moment whether to send a file or an
adaptive stream, the player first asks the source which kind it will be, then reads it as that
kind, the queued item still naming nothing but itself. An item kept in several files, as an
audiobook often is, is played as those files joined into one item, so its position and seeking
run across the whole book; each file is again asked of the source only as it loads. Spoken word
is queued as such, so the service plays it at the owner's listening speed, tells the system it
is speech, and turns previous and next into short jumps. The service tells each item's source when
it starts, how it goes and where it stops, for servers that remember where things were left. A
source whose songs can fail one at a time while the rest still play (the YouTube Music catalogue)
asks for a failed song to be passed over: the player loads it once more if the source let go of
an address that may have run out, then moves on to the next, at most a few in a row, and now
playing says in one line which song could not be played.
Podcasts subscribed to by feed address are a source of their own (`sources/feeds/`), always
present beside the phone's: feeds are read with a streaming pull parser that refuses document
type declarations, and with limits on size and time; ids name feeds and episodes by a hash of
their addresses, since a private feed's address is as good as a password. For the same reason
the subscriptions file (`feeds.json`, which holds those addresses in plain text) is left out of
cloud backups; it does go along in a direct phone-to-phone transfer. A gpodder sync account
(`sources/gpodder/`) lists nothing itself and keeps those subscriptions and places in step with
the server (gpodder.net API version 2).
`CombinedSource` puts every source together as one `MediaSource`, merging
the paged lists in name order and sending anything about one item to the source named in its
id; the music screens and the player use it and never learn where an item came from.

Accounts live in `sources/`: the address and user name in preferences, the sign-in sealed with
a key held in the Android Keystore and left out of backups. Plain http addresses are allowed,
since home servers often use them, and the sign-in form warns when an address is not https;
certificates are always checked, against the system's and any the owner installed.

Automation lives in `automation/`. An action has a stable id, a name, a kind, a live state in
words where there is one, and a risk: plain fires on a tap, guarded only after a confirmation
and a completed hold; one that needs a code always goes through the confirmation. `tap`,
`afterHold` and `pinTap` are the one rule for what a tap does, and the only code that can make
a `FireRequest`. An `ActionProvider` lists its actions and fires one; an `ActionSource` is a kind
of action whether set up or not, and gives the page its sections (only kinds with something
chosen), the section an action lives in, and what a pin stands for, without a network call.
Setting a kind up is done on the settings page in `settings/AutomationPage.kt`, which has one
part per source. The page and home are built from the
registered sources, and a source with no page of its own is shown through `GenericSection`, so a
further kind joins by adding a source in `Automation`. `ActionFirer` sends each request to its
provider once, turning away a second tap while the first is under way. Providers never retry an
action: their client does not follow redirects, does not retry a dropped connection, keeps no
idle connection to reuse, drops a 503's Retry-After before OkHttp can act on it, and fails any
second attempt within one call before it goes out. A failure once the request is on its way is
told apart from one before it left, so the row never says "cannot be reached" for an action
that may have arrived. The confirming hold is timed on the clock (`HoldRule.kt`), not by an
animation. The Home Assistant
provider (`automation/homeassistant/`) uses the REST API: `GET /api/`, `GET /api/config`,
`GET /api/states`, `GET /api/states/<entity_id>` (the lock poll reads only the chosen locks
this way) and `POST /api/services/<domain>/<service>`
(scene `turn_on`, lock `lock` and `unlock`). Its server is an account like the media servers,
its token sealed the same way; the chosen entities and their order are kept in preferences, and
the last full read (ids, states, names, whether a lock wants a code) in a no-backup file.
`HaRoute` picks between the outside and home network addresses by `planRoute`, a pure rule
over what `Networks` reports (`PhoneNetworks` on the phone), and holds every call to a
`Deadline` shared by both addresses. Web hooks (`automation/webhooks/`) are kept as one sealed list beside
the sign-ins, left out of backups with them.

Pictures live in `pictures/`, fed by an Immich server (`sources/immich/`). Its account joins the
library like the media servers but lists no music or video there: it is there so its thumbnails
load through the artwork loader and its videos play through the player by late address, so the
key never reaches a queued item, the media session or the artwork cache's keys. The key goes
only in the `x-api-key` header, and its own calls follow redirects only on the same server, so
they never hand it to another host. Video playback and pictures follow a redirect anywhere, but
the key goes along only on the same server (see below). It uses Immich's REST API as it stands from version 2 through the 3.4
series: `GET /api/server/ping` and `GET /api/users/me` to sign in, `GET /api/albums`,
`GET /api/timeline/buckets` and `GET /api/timeline/bucket` (the months, and each month's pictures,
for the whole timeline or one album), `GET /api/assets/<id>` and `GET /api/assets/<id>/original`
to share, and `GET /api/assets/<id>/thumbnail` (thumbnail, preview or full size) and
`GET /api/assets/<id>/video/playback` as the loaders' addresses.

Offline listening lives in `offline/`, at the level of the player, so every source whose items
load late takes part without knowing it. One Media3 cache holds both what was played and what
is kept, in the app's no-backup storage, filed by each item's late address (its id and, for an
item in several files, the file's place), so neither the cache's index nor the persisted
download requests hold anything but the item's name; the real address is still made by the
source only as a file loads, while playing or downloading, and the address the cache would note
for a redirect is replaced by the late one. Streams are read through OkHttp
(`media/StreamHttp.kt`), as are the servers' own calls, covers and full-size pictures, all with
one rule for redirects (`sources/Http.kt`): a redirect on the same server keeps the request whole;
one to another host or port, or from https down to http, is followed with only the headers that
name no one (the agent, the range wanted, what is accepted, the site a stream host expects), so a
key or token in a header never reaches another server, and does not come back on a later hop.
Immich's and Vikunja's calls do not follow those at all. A request with a body follows a redirect
only on its own server, and only one that keeps its method. The player reads audio through the cache, writing
what streams into it. Beside an item's first file the cache notes the lengths of its files (and
nothing else), so an item whose every file is there plays without asking its source; with no
answer from the source, what is there of it plays as far as it goes. Its own evictor holds what
is not kept to the chosen size, least recently used first, and never drops a kept item. Keeping
is a list of kept items and groups (`KeptBook`), each item staying while it was kept by itself
or belongs to a kept album, playlist or podcast; downloads run through Media3's download manager
in a foreground service of the data sync kind, rescheduled through the job scheduler by a job of
its own that, when Android will not let it start the service from the background, tries again
later (the launcher also starts it on coming to the front). At start the download index and the
kept list are brought together again: a kept file the index lacks, or calls done with nothing on
the phone, is asked for, and downloads of items no longer kept are removed. A source
in the library is wrapped so that, while it cannot be reached, its lists answer from what is kept.
A source that may hand out another file for the same item on a later ask (the YouTube Music
catalogue, which offers each song in several formats) names each copy (its format and length);
the name is noted beside the item's lengths, and a copy other than the one partly on the phone
first lets go of what is there (and downloads a kept item again from the start), so bytes of two
copies are never joined. The other sources serve one file per item and name none. Nothing of an
item whose source has left the library plays, not even from the phone: the player is refused
before it reads, and so is every load of it. Each server cover fetched is also kept in the app's
cache (up to 64 MB, named by a hash of the cover and its size, never by an address with a sign-in) and shown from there
when it cannot be fetched, so lists keep their covers offline.

## Network

Every network call goes through one HTTP client (`sources/Http.kt`) that knows how far the
phone's network reaches (`net/`): none at all, a local network only (home Wi-Fi whose router
has lost its uplink), or the internet. With none, a call fails at once without trying and the
screen says "offline"; with a local network only, calls to the owner's own servers still go
out, and services only on the internet (Google Keep, YouTube Music, F-Droid, the release check)
fail at once. While Android carries the internet over mobile data because the Wi-Fi has none,
a call to an address that can only be at home (a private address, or a name only the home
network knows, or the host of one of the owner's own servers) is sent through the Wi-Fi all the
same, so home servers stay reachable. Every call is held to five seconds to connect, fifteen
to read and twenty in all (downloads of large files to thirty seconds without a byte).

Two shared systems sit on top, and every network feature uses them rather than a way of its own.

- `net/Fetch.kt` is how everything reads. One `Gate` sits on the shared client, and on the one
  sign-in that cannot use it (Google's, which must not offer ALPN): it refuses at once with no
  network (or no internet, for an internet service), lets a server that just failed to answer
  rest for half a minute so its next requests fail at once instead of each waiting out a
  timeout (until it answers, the network changes, or you ask again), and lets at most eight
  requests be on their way at once across the app, covers included. Every failure is named once
  (`classify`: offline, unreachable, sign-in refused, certificate not trusted, an answer that
  cannot be read) and every screen words it the same way: offline is the phone, unreachable is
  the server. `SavedAnswers` keeps answers that hold no sign-in in no-backup storage (up to 16 MB
  per account; covers 64 MB in the cache), and `cacheFirst` is the one cache-first read: a saved
  answer shows at once and the server is asked afterwards; a saved answer stands in only while
  the server cannot be reached, never for a refused sign-in, an untrusted certificate or a bad
  answer. Letting saved answers go and saving one take the same lock, so an answer still on its
  way when an account goes never comes back.
- `net/Outbox.kt` is how everything that changes something is sent: ratings, places in books,
  Keep ticks, Vikunja ticks and new tasks, and listens. Each change is written to the outbox of
  the account it was made as (its server, its user there, and the account on this phone) before
  the screen shows it as made, in no-backup storage outside the settings export. One actor per
  outbox sends them in order, each read again just before it goes. A change to something that
  takes only its newest value (a rating, a place, a tick) replaces one still waiting; a new task
  goes exactly once. Each attempt ends one of four ways: sent; never left the phone (it stays
  queued); sent with no answer (it stays, and is checked before it goes again); or refused (it
  goes, or, for a new task, stays with a line until you act). Signing an account in to another
  server or as another user starts a new outbox, and what waited for the old one is let go,
  never sent as the new one. A report made while playing takes its turn in the same actor, so a
  place waiting can never be written over a newer one.

What waits goes out at start if there is a network, whenever the network comes back, every three
minutes while the phone stays online (for a server that was down), and as soon as a read finds
its server answering. Nothing at start waits on the network.

`Playback` is the one object screens use to play things: it exposes the current item, play
state, position, duration, queue, shuffle and repeat as `StateFlow`s and sends commands to a
Media3 `MediaSessionService`, which keeps music going in the background with the system media
controls, headset buttons, audio focus and pausing when headphones are pulled out. Video plays
through the same player and session: the video screen hands `Playback` its surface, starting
videos puts the music queue aside, and closing the player puts it back. The service tells the
system it is playing a film's sound rather than music whenever the current item is a video.

## The motion framework

Everything in `motion/`, `ui/Components.kt` and `ui/Pivot.kt` exists to make screens move the Zune HD way,
so that a new screen gets the behaviour by declaring what its parts are. Timings and
distances follow the device: durations are counted in frames at 60 per second, distances in
units of a canvas 272 wide, and movement is in depth (things arrive from behind and leave
toward you), not sideways.

- `GemMotion` / `Settle`: the frame counts and the fast-start, long-settle easing.
- `GemNavigator` / `GemNavHost`: a back stack driven by one clock. Forward takes 29 frames,
  back 19; both screens stay on screen and each element animates itself. A screen whose
  `NavTiming` flips (the video player) instead turns over like a card with the page it
  replaces, 40 frames each way (`PageFlip`), seen from the same viewing distance as the tilt
  and every move in depth (`Perspective`).
- `ScreenMotion`: what kind of screen each one is (a library list, a setting's page, a form,
  an item page, a genre's page, home and so on), declared once per screen in `Screen.motion`
  (`ScreenKinds.kt`, which lists every screen with no catch-all). Each kind is one row of a
  single table: its `NavTiming`, and the `Moves` of its content, its item title lines and its
  section strip. The navigator provides the screen's kind to everything on it, so a screen
  gets its motion by being of a kind rather than by passing numbers.
- `GiantHeader`: the tapped menu word, grown to 3.75 times its size, dimmed, behind the top of
  the page and cropped by the screen. It flies from the word's place and back, and grows on
  and fades out when you go a level deeper.
- `Modifier.gemContent()`, `gemHeader()`, `gemStrip()`: the page body, an item page's title
  lines and a twist page's strip, each moving as its screen's kind declares. The strip holds
  still while you go deeper and fades up in place when you come back. The body arrives
  as one block; rows never fade in one by one.
- `GemPivot`: the twist strip of section names over swipeable pages. The sections loop: the
  current name sits at the left and every other follows it in order, round past the last to
  the first, so a swipe either way always reaches the next one, and a tapped name is reached
  the shortest way round. The names can be dragged as well as the content. The section in view
  is held by its name: when sections come or go, on screen or while the twist was away, it stays
  on (or comes back to) that section, which keeps what it held. `PivotState` owns every change of
  section: tapping a name, flinging the names and letting go of the content all end in the same
  14-frame timed move
  (`SectionMoves`: the old section slides 80 units toward its side and fades as the new one
  comes in from the other side; a section may start slowly as it arrives from the right).
  Dragging the content pulls only the section in view on the edge curve (`SectionPull`); let
  go past 20 units or at flick speed it changes section, otherwise it settles back. The strip
  moves on its own, never inside the sections' move: the twist takes its page's content move
  onto the sections alone (`gemContentTaken`), and library twist pages are a `SectionList`,
  whose sections move only in depth. A page that moves the twist itself keeps a `PivotState`.
  The messaging page arrives more slowly, its strip growing from further down.
- `Modifier.gemMotion(Moves)`: one part's own move in depth for each kind of transition, with
  its delay and length in frames; the kinds' tables are built from it, and now playing moves
  its many parts with it directly. Every move is drawn by `Depth.at`: the distance is what is
  eased, and the drawn scale follows from it, so a part swells as it nears the glass.
- `GemCanvas`: a fixed layout fitted to whatever room the screen has, upright (now playing,
  272 units wide) or turned (the video controls, 480 wide), with type shrunk to match. A
  screen can ask for the height left over on a tall phone and share it out itself. Text it
  places by position uses `TextStyle.tight()`, so each line is exactly as tall as its type.
- `GemItemPage`, `HeaderPicture`, `GemToolbar`, `RoundButton`: the page about one thing, the
  faint picture behind its header, and the round icon buttons.
- `rememberHold` / `gemHold`: library rows light up when held, then open their menu. Rows
  of people and messages take a shorter first stage and menu wait.
- `GemWideButton`, `GemTextBox`, `Hairline`: the full-width action row (send), the
  translucent box to type into, and the faint feathered line between blocks.
- `Modifier.gemCard()` / `TiltSensor`: the whole screen turns as one card as the device is
  moved, up to 5 degrees about axes in the screen, then settles flat when it is held still.
  Parts placed in depth (the page header in front, home's back layer, parts mid-transition)
  shift across the card by their depth, so the layers separate. It reads the device's whole
  orientation where it can (game rotation vector, then rotation vector where a gyroscope backs
  it), so turning an upright phone left and right swings it too; otherwise the gravity sensor,
  then the accelerometer, smoothed. It listens only while the launcher is in front, and a still
  screen redraws nothing (the sensor still reads sixty times a second).
  The card sits once at the root, so every screen and the menus over them turn together; the
  video player rests it (`PauseTilt`), and leaving the front lets a swing already moving settle.
- `Modifier.gemPress`: a highlight while held that fades on release; nothing moves.
- `motion/Edge.kt`: one edge and one release for everything that moves under a finger.
  `GemOverscrollFactory`, provided once at the root, gives every list, grid, scrolling column
  and pager the same end: pulled past it the content moves as one rigid sheet on the
  `RubberBand` curve (half the finger's travel at first, stiffening toward an eighth of its
  length), never stretched or lit, and eases back in 19 frames; `edgeOffset()` lets a part
  drawn beside a list keep level with it. `GemRelease` is the rule for a let-go drag: a flick
  past 264 units a second, or a drag past its threshold, goes on and runs out what is left at
  the pace of a whole 19-frame step; anything less settles back softly. `gemSnapFling` applies
  it to a pager.
- Context menu and letter picker overlays with their own short arrivals.

No Material components are used.

## Install

Every merge to `main` is published as a signed release on GitHub, and the easiest way to get
them and keep them updated is [Obtainium](https://github.com/ImranR98/Obtainium): tap
**Add App**, paste `https://github.com/xerootg/gemstone` as the source URL, and tap
**Add**. Obtainium follows that repository URL, installs the APK from the newest release and
offers each new one as an update. You can also download `gemstone-<version>.apk` from
the [releases page](https://github.com/xerootg/gemstone/releases) yourself.

A copy installed before the project took the name gemstone has another application id, so a
release installs beside it rather than over it. To move across, export from the old copy
(settings, backup), import the file into the new one, then uninstall the old copy.

Settings, updates, asks GitHub's public releases API (over https, without any sign-in) for the
newest release whenever the page opens, and otherwise at most once a day when the launcher comes
to the front on an unmetered network; a daily check that fails is not tried again until the next
day. When a newer release is out, the page and the settings
list say which, and the page offers "update with obtainium" (which opens Obtainium on this
launcher) and "open the release page". The launcher never downloads or installs itself.

Versions are `<series>.<build>`: the series is the one line in `VERSION_SERIES`, bumped by hand
for a new series, and the build number rises with every release.

Release builds are signed with the project's release key, and a build you make yourself is
signed with your local debug key. Android will not update an app across different keys, so
if a debug build is installed, uninstall it once before installing a release (and the other
way round).

## Building

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Needs the Android SDK with platform 36; put its path in `local.properties` as `sdk.dir=...`.

## Credits

- Typeface: [Selawik](https://github.com/microsoft/Selawik) by Microsoft, under the SIL Open
  Font License 1.1 (`third_party/selawik/LICENSE.txt`).
- Launcher plumbing (profile-aware app listing, package visibility, opening the notification
  shade) follows the approach of [Olauncher](https://github.com/tanujnotes/Olauncher), GPL v3.
- The YouTube Music client follows how [InnerTune](https://github.com/z-huang/InnerTune) (GPL v3,
  itself derived from [ViMusic](https://github.com/vfsfitvnm/ViMusic), GPL v3) calls the web
  client's interface and reads its answers (`third_party/innertune/NOTICE`).
- AirPods and Beats: how their broadcasts are decoded and opened with the set's keys, the table
  of models and the settings each takes, and the messages of the direct connection (its opening,
  the key request and every setting) follow [CAPod](https://github.com/d4rken-org/capod) by
  Matthias Urhahn (d4rken), GPL v3, kept in their own package (`earbuds/capod/`,
  `third_party/capod/NOTICE`); its tests use broadcasts, keys and frames from CAPod's test suite,
  including the opening and key answers it captured from real sets. Opening the direct connection
  through the hidden classic channel call, when the public socket settings refuse it, follows
  CAPod's approach.
- The hidden-interface exemption for the Bluetooth classes is CAPod's, kept with its other code in
  `earbuds/capod/`; CAPod's is based on
  [AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) by LSPosed, Apache
  License 2.0 (`third_party/hiddenapibypass/NOTICE`).
- Signing in to YouTube Music follows InnerTune's browser-view sign-in and request signing, and
  [Metrolist](https://github.com/MetrolistGroup/Metrolist) (GPL v3, derived from InnerTune) for telling
  signed-out answers, reading ratings from answers and the library's pages (`third_party/metrolist/NOTICE`).
- Songs from YouTube Music are played with streams found by
  [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor), GPL v3 or later, used as a
  library with its own dependencies (`third_party/newpipe-extractor/NOTICE`).
- Google Keep: signing in follows [gpsoauth](https://github.com/simon-weber/gpsoauth) by Simon
  Weber, MIT licence (`third_party/gpsoauth/LICENSE`), for the token exchange and the access-token
  request; reading and ticking the notes follows [gkeepapi](https://github.com/kiwiz/gkeepapi) by
  Kai Zhong, MIT licence (`third_party/gkeepapi/LICENSE`), for the notes sync call and its nodes.
- The settings export's key is made from its passphrase with Argon2id from the
  [Bouncy Castle](https://www.bouncycastle.org) Crypto APIs for Java, used as a library under the
  Bouncy Castle licence, an MIT licence (`third_party/bouncycastle/LICENSE`).

## Not affiliated with Microsoft

This is an independent, non-commercial, open-source project. It is not affiliated with,
endorsed by, sponsored by, approved by, or in any way officially connected with Microsoft
Corporation or any of its subsidiaries. It is not a Microsoft product, and Microsoft provides
no support for it.

Zune and Zune HD were products of Microsoft Corporation, discontinued years ago. Those names
are used here only to describe the style of interface this project recreates. No claim of
ownership over them is made, and their use here does not suggest any endorsement.

This project does not contain or distribute any Microsoft software, firmware, source code,
artwork, icons, sounds or other assets, with one exception: the Selawik typeface, which
Microsoft publishes under the SIL Open Font License 1.1 and which is included under that
licence (`third_party/selawik/LICENSE.txt`). Everything else is the project's own work or is
used under the open-source licences credited above.

It is likewise not affiliated with or endorsed by Google or YouTube. YouTube Music and Google
Keep are trademarks of Google LLC. All other trademarks belong to their respective owners.

Anyone with a concern about rights in this project is asked to open an issue on the
repository, so it can be looked at and addressed.
