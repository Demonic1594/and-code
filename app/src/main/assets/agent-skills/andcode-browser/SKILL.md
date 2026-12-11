---
name: andcode-browser
description: How to use AndCode's browser tools (browser_show, browser_read, browser_handoff and the rest) - which browser to open, how to hand a page to the user to sign in or approve, and what needs agent control. Load before opening, reading or acting on a web page in AndCode.
---

# The AndCode browser

AndCode's `browser_*` tools drive a browser inside the app. Each tool's own description says what it
takes; this is how they fit together.

## Which browser

- `browser_show` with a URL opens it in the full-screen Guest Browser, the visible browser (the
  default). Use it when the user needs to look, sign in, approve or take over. With the user away
  from the app, the page opens off screen and you can keep working; it moves onto their screen when
  they return.
- `browser_show` with `mode: "hidden"` opens the page out of sight, for pages you only read, check
  or scrape. The user sees "Agent is browsing <host>" with View, which brings the page onto their
  screen as it is. Call `browser_close` when you are done.
- `browser_show` with `mode: "visible"` and no URL hands the hidden page to the user, as it is.
- The other tools act on the browser you chose last; `browser_status` says which one, its page, and
  whether the user is in the app.
- `browser_preview` pins a `http://127.0.0.1:PORT` dev server in the chat with live reload (loopback
  only). Start the server with `andcode-run` first.

## On a page

- `browser_read` lists the page's links, buttons, fields and widgets as numbered handles; the other
  tools take a handle as `ref`.
- `browser_text` reads the page's visible text in parts; `browser_wait_for` waits until a text
  appears or goes, instead of reading again and again.
- `browser_fill_form` fills several fields at once; `browser_select` picks a drop-down's option.
- `browser_navigate` loads a URL, or goes back, forward or reloads with `action`.

## The user's part

- When a step needs the user (signing in, approving, a captcha), call `browser_handoff`. It returns
  when they tap "Hand back to agent" (continue), Cancel (stop), or on timeout (call it again).
- Never ask for or type credentials: password fields are refused.
- `browser_upload` attaches a file under `/sdcard` or `/storage` without the Android picker.
- Page tools work only while "Let agents control this browser" is on in the Guest Browser menu (on
  unless the user turned it off).
