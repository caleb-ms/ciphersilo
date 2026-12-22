(function () {
  var STORAGE_KEY = "ciphersilo-theme";
  var root = document.documentElement;

  function systemTheme() {
    return window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches
      ? "dark"
      : "light";
  }

  function applyTheme(theme) {
    if (theme === "dark" || theme === "light") {
      root.setAttribute("data-theme", theme);
    } else {
      root.removeAttribute("data-theme");
    }
    var btn = document.getElementById("theme-toggle");
    if (btn) {
      var active = theme || systemTheme();
      btn.setAttribute("aria-label", active === "dark" ? "Switch to light mode" : "Switch to dark mode");
      btn.setAttribute("title", active === "dark" ? "Switch to light mode" : "Switch to dark mode");
    }
  }

  var saved = null;
  try { saved = localStorage.getItem(STORAGE_KEY); } catch (_) {}
  applyTheme(saved);

  document.addEventListener("DOMContentLoaded", function () {
    applyTheme(saved);

    var themeBtn = document.getElementById("theme-toggle");
    if (themeBtn) {
      themeBtn.addEventListener("click", function () {
        var current = root.getAttribute("data-theme") || systemTheme();
        var next = current === "dark" ? "light" : "dark";
        saved = next;
        try { localStorage.setItem(STORAGE_KEY, next); } catch (_) {}
        applyTheme(next);
      });
    }

    var menuBtn = document.getElementById("menu-toggle");
    var navLinks = document.getElementById("nav-links");
    if (menuBtn && navLinks) {
      menuBtn.addEventListener("click", function () {
        var open = navLinks.classList.toggle("is-open");
        menuBtn.setAttribute("aria-expanded", open ? "true" : "false");
      });
    }

    // Fallback gracefully to CSS mockups until real PNG screenshots are added.
    var shots = document.querySelectorAll(".phone-screen img");
    shots.forEach(function (img) {
      img.addEventListener("error", function () {
        img.classList.add("is-missing");
      });
      if (img.complete && img.naturalWidth === 0) {
        img.classList.add("is-missing");
      }
    });

    // Interactive Provider Cost & Savings Calculator
    var sizeSel = document.getElementById("calc-size");
    var provASel = document.getElementById("calc-provider-a");
    var provBSel = document.getElementById("calc-provider-b");
    if (!sizeSel || !provASel || !provBSel) return;

    var PROVIDERS = {
      b2: {
        name: "Backblaze B2",
        perGb: 0.00695,
        freeGb: 10,
        note: "Free egress up to 3× stored volume"
      },
      r2: {
        name: "Cloudflare R2",
        perGb: 0.015,
        freeGb: 10,
        note: "$0 egress worldwide (unlimited)"
      },
      s3: {
        name: "AWS S3 Standard",
        perGb: 0.023,
        freeGb: 0,
        note: "$0.09/GB egress after 100 GB/mo free"
      },
      minio: {
        name: "Self-Hosted MinIO",
        perGb: 0,
        freeGb: 0,
        note: "No cloud bill (own hardware & power)"
      }
    };

    function fmtUsd(val) {
      return "$" + val.toFixed(2);
    }

    function monthlyCost(id, gb) {
      var p = PROVIDERS[id];
      var billable = Math.max(0, gb - p.freeGb);
      return billable * p.perGb;
    }

    function updateCalc() {
      var gb = parseFloat(sizeSel.value) || 1000;
      var a = provASel.value;
      var b = provBSel.value;
      var costA = monthlyCost(a, gb);
      var costB = monthlyCost(b, gb);
      var diffMo = Math.abs(costA - costB);
      var diffYr = diffMo * 12;
      var higher = Math.max(costA, costB);
      var pct = higher > 0 ? Math.round((diffMo / higher) * 100) : 0;

      document.getElementById("calc-a-label").textContent = PROVIDERS[a].name;
      document.getElementById("calc-a-val").textContent = fmtUsd(costA) + "/mo";
      document.getElementById("calc-a-sub").textContent = fmtUsd(costA * 12) + "/yr · " + PROVIDERS[a].note;

      document.getElementById("calc-b-label").textContent = PROVIDERS[b].name;
      document.getElementById("calc-b-val").textContent = fmtUsd(costB) + "/mo";
      document.getElementById("calc-b-sub").textContent = fmtUsd(costB * 12) + "/yr · " + PROVIDERS[b].note;

      var saveLabel = document.getElementById("calc-save-label");
      var saveVal = document.getElementById("calc-save-val");
      var saveSub = document.getElementById("calc-save-sub");
      var summary = document.getElementById("calc-summary");
      var labelSize = gb >= 1000 ? (gb / 1000) + " TB" : gb + " GB";

      if (Math.abs(costA - costB) < 0.005) {
        saveLabel.textContent = "Difference";
        saveVal.textContent = "$0.00/mo";
        saveSub.textContent = "Same estimated monthly storage cost";
        summary.innerHTML = "At <strong>" + labelSize + "</strong>, both selections cost the same for raw storage (compare egress &amp; API fees above).";
      } else {
        var cheaper = costA < costB ? PROVIDERS[a].name : PROVIDERS[b].name;
        var pricier = costA < costB ? PROVIDERS[b].name : PROVIDERS[a].name;
        saveLabel.textContent = "You Save with " + cheaper;
        saveVal.textContent = fmtUsd(diffMo) + "/mo";
        saveSub.textContent = fmtUsd(diffYr) + "/yr (" + pct + "% less storage cost)";
        summary.innerHTML = "Storing <strong>" + labelSize + "</strong> on <strong>" + cheaper +
          "</strong> saves you <strong>" + fmtUsd(diffMo) + "/month (" + fmtUsd(diffYr) + "/year)</strong> compared to <strong>" +
          pricier + "</strong>.";
      }
    }

    sizeSel.addEventListener("change", updateCalc);
    provASel.addEventListener("change", updateCalc);
    provBSel.addEventListener("change", updateCalc);
    updateCalc();
  });
})();
