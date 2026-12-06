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
