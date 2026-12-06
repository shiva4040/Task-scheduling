const FLOWS = {
  cached: {
    title: "Cached Replay + End-of-Action Verification (< 50ms startup)",
    summary: "When a command has already been learned, Task Scheduling v2 replays the locally recorded steps immediately—even offline—then verifies the final screen state.",
    steps: [
      { tag: "Step 1", title: "Hybrid Voice Input", desc: "Online STT API transcribes fast when connected; falls back to offline Whisper.cpp automatically." },
      { tag: "Step 2", title: "Local Cache Hit", desc: "V2AutomationOrchestrator finds the calibrated workflow in local JSON storage." },
      { tag: "Step 3", title: "Instant Gesture Replay", desc: "AccessibilityService dispatches recorded taps, swipes, and Home actions with zero AI wait." },
      { tag: "Step 4", title: "Final Verification", desc: "Captures final screenshot & UI nodes; if wrong screen opened, auto-revises steps." }
    ]
  },
  discovery: {
    title: "First-Time AI Discovery Loop (Auto-Saves for Future Replay)",
    summary: "For brand-new commands, the app gathers device context & screenshots, consults your laptop server step-by-step, and saves the resulting workflow.",
    steps: [
      { tag: "Step 1", title: "Device Context", desc: "Collects brand, model, UI skin (OneUI/MIUI/Pixel), Android version, and screen dimensions." },
      { tag: "Step 2", title: "Screenshot + UI Tree", desc: "Captures compressed 720p JPEG + clickable Accessibility nodes with exact coordinates." },
      { tag: "Step 3", title: "Laptop AI Planner", desc: "FastAPI server (RTX 3050 local VLM/Hybrid or Cloud API) returns the next action & (x, y)." },
      { tag: "Step 4", title: "Execute & Save", desc: "Executes step, loops until Done, returns Home, and saves calibrated steps locally." }
    ]
  },
  refresh: {
    title: "24-Hour Silent Screen-Off Refresh (Zero User Interruption)",
    summary: "Every 24 hours, while the phone screen is OFF, cached v2 workflows are silently checked for shifted coordinates.",
    steps: [
      { tag: "Step 1", title: "24h Alarm Trigger", desc: "WorkflowRefreshScheduler wakes up once per day via AlarmManager." },
      { tag: "Step 2", title: "Screen-Off Guard", desc: "Checks !PowerManager.isInteractive — skips immediately if the user is using the phone." },
      { tag: "Step 3", title: "Authenticated Sync", desc: "Sends workflow metadata to /v2/refresh-workflow using X-TS-Token." },
      { tag: "Step 4", title: "Coordinate Update", desc: "Updates any shifted element coordinates locally so offline replay stays accurate." }
    ]
  }
};

function renderFlow(mode) {
  const data = FLOWS[mode];
  const panel = document.getElementById("analyzer-panel");
  if (!panel || !data) return;

  panel.innerHTML = `
    <h3>${data.title}</h3>
    <p class="muted" style="margin-top:6px;">${data.summary}</p>
    <div class="flow-steps">
      ${data.steps.map(s => `
        <div class="flow-node">
          <span class="step-tag">${s.tag}</span>
          <h4>${s.title}</h4>
          <p>${s.desc}</p>
        </div>
      `).join("")}
    </div>
  `;
}

document.querySelectorAll(".tab-btn").forEach(btn => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".tab-btn").forEach(b => b.classList.remove("active"));
    btn.classList.add("active");
    renderFlow(btn.dataset.mode);
  });
});

renderFlow("cached");

// Fetch live APK release metadata from GitHub Releases
fetch("https://api.github.com/repos/shiva4040/Task-scheduling/releases/tags/v2.0.0-latest")
  .then(r => (r.ok ? r.json() : null))
  .then(release => {
    if (!release || !Array.isArray(release.assets)) return;
    const apk = release.assets.find(a => a.name && a.name.endsWith(".apk"));
    if (!apk) return;
    const btn = document.getElementById("apk-download-btn");
    const meta = document.getElementById("release-meta");
    if (btn && apk.browser_download_url) {
      btn.href = apk.browser_download_url;
    }
    if (meta && apk.size) {
      const mb = (apk.size / (1024 * 1024)).toFixed(1);
      meta.innerHTML = `<strong>APK Size:</strong> <code>${mb} MB</code> • <strong>Tag:</strong> <code>${release.tag_name}</code>`;
    }
  })
  .catch(() => {});
