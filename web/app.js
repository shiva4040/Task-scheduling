const EXECUTION_MODES = {
  cached: {
    summary: "Previously learned commands replay directly from local storage in milliseconds, even when offline.",
    steps: [
      { num: "01", title: "Voice capture", desc: "Online STT transcribes when connected; Whisper.cpp handles offline audio automatically." },
      { num: "02", title: "Cache lookup", desc: "Matches the command against calibrated workflows stored locally on the phone." },
      { num: "03", title: "Gesture replay", desc: "AccessibilityService dispatches the recorded taps, swipes, and Home actions." },
      { num: "04", title: "Outcome check", desc: "Verifies the final screen state and auto-revises steps if an error screen appears." }
    ]
  },
  discovery: {
    summary: "New commands are analyzed step-by-step by your laptop server, executed, and saved for future offline replay.",
    steps: [
      { num: "01", title: "Device context", desc: "Collects manufacturer, model, UI skin, Android version, and screen dimensions." },
      { num: "02", title: "Screen capture", desc: "Captures a compressed screenshot and clickable Accessibility UI nodes." },
      { num: "03", title: "Step planning", desc: "Laptop server returns the next action and coordinates over authenticated HTTP." },
      { num: "04", title: "Save workflow", desc: "Returns Home on completion and saves all steps locally as a calibrated workflow." }
    ]
  },
  refresh: {
    summary: "Every 24 hours, cached workflows are checked silently while the device screen is off.",
    steps: [
      { num: "01", title: "Daily schedule", desc: "AlarmManager triggers the background refresh check once every 24 hours." },
      { num: "02", title: "Screen-off guard", desc: "Checks PowerManager.isInteractive and skips if the user is actively using the phone." },
      { num: "03", title: "Server sync", desc: "Posts saved step targets to /v2/refresh-workflow with the X-TS-Token header." },
      { num: "04", title: "Coordinate update", desc: "Updates any shifted element coordinates locally without interrupting the user." }
    ]
  }
};

function renderMode(mode) {
  const data = EXECUTION_MODES[mode];
  const panel = document.getElementById("flow-panel");
  if (!panel || !data) return;

  panel.innerHTML = `
    <p class="flow-summary">${data.summary}</p>
    <div class="flow-steps">
      ${data.steps.map(s => `
        <div class="flow-step">
          <span>${s.num}</span>
          <h4>${s.title}</h4>
          <p>${s.desc}</p>
        </div>
      `).join("")}
    </div>
  `;
}

document.querySelectorAll(".tab").forEach(tab => {
  tab.addEventListener("click", () => {
    document.querySelectorAll(".tab").forEach(t => t.classList.remove("active"));
    tab.classList.add("active");
    renderMode(tab.dataset.mode);
  });
});

renderMode("cached");

fetch("https://api.github.com/repos/shiva4040/Task-scheduling/releases/latest")
  .then(res => (res.ok ? res.json() : null))
  .then(release => {
    if (!release) return;
    const tag = release.tag_name || "latest";
    const navVer = document.getElementById("nav-version");
    if (navVer) navVer.textContent = tag;

    const btn = document.getElementById("apk-download-btn");
    const meta = document.getElementById("release-meta");
    const apk = Array.isArray(release.assets)
      ? release.assets.find(a => a.name && a.name.endsWith(".apk"))
      : null;

    if (btn) {
      btn.textContent = `Download Latest APK (${tag})`;
      if (apk && apk.browser_download_url) {
        btn.href = apk.browser_download_url;
        btn.setAttribute("download", apk.name || "TaskScheduling.apk");
      }
    }
    if (meta) {
      if (apk && apk.size) {
        const mb = (apk.size / (1024 * 1024)).toFixed(1);
        meta.innerHTML = `<code>${tag} (${mb} MB)</code>`;
      } else {
        meta.innerHTML = `<code>${tag}</code>`;
      }
    }
  })
  .catch(() => {});

// Restricted Admin Section (only shown when ?admin=1 and email matches shiva19503@gmail.com)
const ADMIN_EMAIL = "shiva19503@gmail.com";
const adminSection = document.getElementById("admin-section");
const adminGate = document.getElementById("admin-gate");
const adminUnlocked = document.getElementById("admin-unlocked");
const adminMsg = document.getElementById("admin-gate-msg");

function unlockAdminIfAuthorized(email) {
  if ((email || "").trim().toLowerCase() === ADMIN_EMAIL) {
    localStorage.setItem("ts_admin_email", ADMIN_EMAIL);
    if (adminSection) adminSection.style.display = "block";
    if (adminGate) adminGate.style.display = "none";
    if (adminUnlocked) adminUnlocked.style.display = "block";
    return true;
  }
  return false;
}

function checkAdminVisibility() {
  const saved = localStorage.getItem("ts_admin_email");
  if (unlockAdminIfAuthorized(saved)) return;
  const params = new URLSearchParams(window.location.search);
  if (params.get("admin") === "1" && adminSection) {
    adminSection.style.display = "block";
  }
}

document.getElementById("admin-trigger")?.addEventListener("click", () => {
  if (adminSection) adminSection.style.display = "block";
});

document.getElementById("admin-send-otp-btn")?.addEventListener("click", async () => {
  const email = (document.getElementById("admin-email-input")?.value || "").trim().toLowerCase();
  const serverUrl = (document.getElementById("admin-server-input")?.value || "http://127.0.0.1:8000").trim().replace(/\/$/, "");
  if (email !== ADMIN_EMAIL) {
    if (adminMsg) {
      adminMsg.textContent = "Access denied. Only shiva19503@gmail.com is authorized.";
      adminMsg.style.color = "#ef4444";
    }
    return;
  }
  try {
    const form = new URLSearchParams({ email });
    const res = await fetch(`${serverUrl}/v2/admin/request-otp`, { method: "POST", body: form });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const otpRow = document.getElementById("admin-otp-row");
    if (otpRow) otpRow.style.display = "flex";
    if (adminMsg) {
      adminMsg.textContent = "6-digit OTP generated! Check your laptop server terminal.";
      adminMsg.style.color = "#10b981";
    }
  } catch (err) {
    if (adminMsg) {
      adminMsg.textContent = "Could not reach laptop server for OTP. Start python main.py first.";
      adminMsg.style.color = "#ef4444";
    }
  }
});

document.getElementById("admin-unlock-btn")?.addEventListener("click", async () => {
  const email = (document.getElementById("admin-email-input")?.value || "").trim().toLowerCase();
  const otp = (document.getElementById("admin-otp-input")?.value || "").trim();
  const serverUrl = (document.getElementById("admin-server-input")?.value || "http://127.0.0.1:8000").trim().replace(/\/$/, "");
  try {
    const form = new URLSearchParams({ email, otp });
    const res = await fetch(`${serverUrl}/v2/admin/verify-otp`, { method: "POST", body: form });
    if (!res.ok) throw new Error("Invalid OTP");
    unlockAdminIfAuthorized(email);
  } catch {
    if (adminMsg) {
      adminMsg.textContent = "Invalid or expired OTP.";
      adminMsg.style.color = "#ef4444";
    }
  }
});

checkAdminVisibility();
