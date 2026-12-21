# Settings and appearance

Settings opens a searchable category list. On phones, choosing a category opens its own page. Android Back returns to the previous page or the same search results and scroll position. At **660 dp** of available width, the category pane stays visible beside the selected page, initially Music storage. Changing width keeps an explicitly opened page. Selecting the Settings tab again returns to the overview.

Search runs locally. It matches categories, controls, seekbar styles, current values, and related words such as “cellular” or “waveform”. A result reveals the setting without changing it. The strongest match is at the bottom on phones and at the top in the persistent pane. The keyboard’s Search action opens that match.

- **Account** shows the username, server, and sign-out action. **MCP tokens** requires an online session. Opening Settings does not fetch tokens. The overview can show the active count after the token list loads; it never stores token records or credentials.
- **About** shows the packaged version and, in release builds only, the update status or installation action. **Credits → JetBrains Mono** opens the bundled font license offline.
- **Customization** contains Crossfade and Seekbar style. Searching for “playback” also finds this group and its controls. All six previews use the player’s renderer with the same example waveform. Selecting a style updates the player immediately without seeking, restarting, or changing the output. The preference is installation-wide. The player still uses Plain when no usable waveform is available.
- **Music storage** shows saved playlists and automatic cache usage. The ring uses the same accounted byte totals as the store; estimates and unavailable storage have no invented split. Cache size and metered-network controls affect the automatic cache. Clearing it requires confirmation and leaves offline playlists intact. Offline mode is available here and on the phone overview.

Android always uses the same dark theme, regardless of device appearance, account, or network mode. Previously saved theme preferences and server-side account colours do not affect the app. Android does not read or write account palettes; the server API and stored preferences are unchanged.
