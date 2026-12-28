# Android WebView compatibility

During staging `apply_opt23.py` installs an adapter in Pi Roam 1.12.0. Chromium before 120 gets translated sign-in and web scripts (esbuild target Chrome 74), compatibility APIs and CSS fallbacks for the mobile layout. Newer Chromium retains the original page. The adapter does not change Pi's sign-in, owners, permissions, CSP or plugin registry. Only static JS/CSS results are cached, by path and source content. The first visit on an older engine can be slower.

The navigation adapter implements the same-document subset used by Pi's history. It cannot enumerate entries from before the document was opened. Without native weak references, object lifetime is longer and finalizer cleanup is unavailable. This is not a replacement for maintaining a current system WebView.

Regression scenario: on Chromium 76 open a fresh local owner link, wait for the launcher, verify visible wallpaper, nonzero icon bounds and Dock, enter Coding, edit text and go back. Repeat on current Chrome and with the same profile after restart. Test the launcher with and without View Transitions. Never publish owner URLs or sign-in storage.
