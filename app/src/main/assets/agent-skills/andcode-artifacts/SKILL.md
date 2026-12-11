---
name: andcode-artifacts
description: How to show the user something visual in AndCode (a page, game, chart, diagram or report) as an artifact file the app previews, and when to run a server instead. Load before writing HTML, SVG, Markdown or an image for the user to look at.
---

# Showing your work in AndCode: artifacts

AndCode previews HTML, SVG, Markdown and image (PNG, JPEG, GIF, WebP) files you write, as
artifacts the user opens from the chat. A previewed file is shown on its own, so anything it
references by relative path does not load.

## Rules

- When the user asks for something visual (a page, a game, a chart, a diagram, a report), write it
  to one of those file types.
- Make an HTML artifact a single self-contained file: CSS in `<style>`, JavaScript in `<script>`,
  and images as inline SVG or `data:` URLs.
- Never reference `./style.css`, `app.js`, `images/logo.png` or any other local file from an
  artifact.
- Libraries from a CDN load only while the phone is online; prefer plain JavaScript and inline SVG
  when you can.
- After writing the file, give the user its path so they can open it from the chat. Do not claim it
  renders without having written the file.

## Right and wrong

```
<!-- Wrong: nothing but the HTML file is loaded -->
<link rel="stylesheet" href="./style.css"><script src="./app.js"></script>

<!-- Right: one file -->
<style>body { font-family: sans-serif }</style>
<script>document.body.append("Hello")</script>
```

- For a chart, draw SVG directly (or an inline `<svg>` in HTML) rather than an image file you
  cannot see.
- For a report, Markdown is enough.

## Artifact or server

A single document, chart or small game is an artifact. A full web application with several files,
a build step or a backend is a server: start it with `andcode-run` (see the `andcode-run` skill)
and give the user its http://localhost:PORT URL, which they open in the app's browser.

## Failures

A very large file may not preview, and unsupported file types are not previewed; tell the user
where the file is instead.
