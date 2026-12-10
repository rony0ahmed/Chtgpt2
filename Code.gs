/**
 * AutoTask — Google Sheet License Backend (Apps Script Web App)
 * =============================================================
 * The Google Sheet IS the admin panel. Each row of the "Licenses"
 * sheet is one license key. The Android app talks to this script
 * over HTTPS (JSON) instead of Firebase/Firestore.
 *
 * SETUP (full guide: SETUP.md in this folder):
 *   1. Create a Google Sheet.
 *   2. Extensions > Apps Script, paste this whole file.
 *   3. Change ADMIN_SECRET and APP_SECRET below.
 *   4. Deploy > New deployment > Web app
 *        Execute as: Me
 *        Who has access: Anyone
 *   5. Copy the Web App URL into the Android app:
 *        app/src/main/java/com/example/data/SheetLicenseConfig.kt
 *
 * Sheet columns (row 1 = header, auto-created if missing):
 *   keyCode | plan | durationDays | status | maxDevices |
 *   boundDeviceIds | ownerUid | ownerEmail | createdByUid |
 *   expiresAtEpochMs | note | createdAt | updatedAt
 *   - status: unused | active | revoked
 *   - boundDeviceIds: device IDs separated by commas
 *   - expiresAtEpochMs / createdAt / updatedAt: epoch milliseconds
 *     (0 = lifetime / empty)
 *
 * API contract (all responses are JSON: { ok: true/false, ... }):
 *   GET  ?action=status&keyCode=..&appSecret=..
 *        -> { ok, license }
 *   GET  ?action=list&adminSecret=..
 *        -> { ok, licenses: [ license, ... ] }
 *   POST { action:"activate", appSecret, keyCode, deviceId, uid, email, expiresAtEpochMs }
 *        -> { ok, license }   (unused -> active, or adds a device)
 *   POST { action:"create", adminSecret, keyCode, plan, durationDays,
 *          maxDevices, createdByUid, note }
 *        -> { ok, license }
 *   POST { action:"revoke", adminSecret, keyCode } -> { ok }
 *   POST { action:"delete", adminSecret, keyCode } -> { ok }
 *   Errors -> { ok:false, error:"not_found" | "unauthorized" | message }
 */

// TODO (owner): change both secrets before deploying!
var ADMIN_SECRET = "CHANGE_ME_ADMIN_SECRET"; // create / revoke / delete / list
var APP_SECRET = "CHANGE_ME_APP_SECRET";     // activate / status (shared with the app)

var SHEET_NAME = "Licenses";
var HEADERS = [
  "keyCode", "plan", "durationDays", "status", "maxDevices",
  "boundDeviceIds", "ownerUid", "ownerEmail", "createdByUid",
  "expiresAtEpochMs", "note", "createdAt", "updatedAt"
];

// ------------------------------------------------------------------
// Entry points
// ------------------------------------------------------------------

function doGet(e) {
  try {
    var p = (e && e.parameter) || {};
    var action = String(p.action || "");
    if (action === "status") {
      requireSecret(p.appSecret, APP_SECRET);
      var license = findLicense_(String(p.keyCode || ""));
      if (!license) return json_({ ok: false, error: "not_found" });
      return json_({ ok: true, license: license });
    }
    if (action === "list") {
      requireSecret(p.adminSecret, ADMIN_SECRET);
      return json_({ ok: true, licenses: listLicenses_() });
    }
    return json_({ ok: false, error: "unknown_action" });
  } catch (err) {
    return error_(err);
  }
}

function doPost(e) {
  try {
    var body = {};
    if (e && e.postData && e.postData.contents) {
      body = JSON.parse(e.postData.contents);
    }
    var action = String(body.action || "");
    switch (action) {
      case "activate":
        requireSecret(body.appSecret, APP_SECRET);
        return json_({ ok: true, license: activate_(body) });
      case "create":
        requireSecret(body.adminSecret, ADMIN_SECRET);
        return json_({ ok: true, license: create_(body) });
      case "revoke":
        requireSecret(body.adminSecret, ADMIN_SECRET);
        updateStatus_(String(body.keyCode || ""), "revoked");
        return json_({ ok: true });
      case "delete":
        requireSecret(body.adminSecret, ADMIN_SECRET);
        deleteLicense_(String(body.keyCode || ""));
        return json_({ ok: true });
      default:
        return json_({ ok: false, error: "unknown_action" });
    }
  } catch (err) {
    return error_(err);
  }
}

// ------------------------------------------------------------------
// Actions
// ------------------------------------------------------------------

function create_(body) {
  var sheet = getSheet_();
  var keyCode = String(body.keyCode || "").trim();
  if (keyCode.length < 8 || keyCode.length > 64) {
    throw new Error("Invalid key length.");
  }
  if (findRow_(sheet, keyCode) > 0) {
    throw new Error("License key already exists.");
  }
  var now = Date.now();
  var row = [
    keyCode,
    String(body.plan || ""),
    Number(body.durationDays || 0),
    "unused",
    Math.max(1, Math.min(10, Number(body.maxDevices || 1))),
    "",
    "",
    "",
    String(body.createdByUid || ""),
    0,
    String(body.note || ""),
    now,
    now
  ];
  sheet.appendRow(row);
  return rowToLicense_(row);
}

function activate_(body) {
  var sheet = getSheet_();
  var lock = LockService.getScriptLock();
  lock.waitLock(10000);
  try {
    var keyCode = String(body.keyCode || "").trim();
    var rowIndex = findRow_(sheet, keyCode);
    if (rowIndex < 0) {
      var notFound = new Error("not_found");
      notFound.code = "not_found";
      throw notFound;
    }
    var values = sheet.getRange(rowIndex, 1, 1, HEADERS.length).getValues()[0];
    var license = rowToLicense_(values);
    var deviceId = String(body.deviceId || "android-device").substring(0, 128);
    var uid = String(body.uid || "");
    var email = String(body.email || "").substring(0, 254);
    var now = Date.now();

    if (license.status === "revoked") {
      throw new Error("This license key has been revoked by Admin.");
    }

    if (license.status === "unused") {
      license.status = "active";
      license.ownerUid = uid;
      license.ownerEmail = email;
      license.boundDeviceIds = [deviceId];
      license.expiresAtEpochMs = Number(body.expiresAtEpochMs || 0);
    } else if (license.status === "active") {
      if (license.ownerUid && license.ownerUid !== uid) {
        throw new Error("This key is already bound to another Google account.");
      }
      if (license.expiresAtEpochMs > 0 && now >= license.expiresAtEpochMs) {
        throw new Error("Cloud license key has expired.");
      }
      if (license.boundDeviceIds.indexOf(deviceId) === -1) {
        if (license.boundDeviceIds.length >= license.maxDevices) {
          throw new Error(
            "Device limit reached (" + license.boundDeviceIds.length + "/" +
            license.maxDevices + ")."
          );
        }
        license.boundDeviceIds.push(deviceId);
      }
      // Keep the owner fields in sync for rows created by hand in the Sheet.
      if (!license.ownerUid) license.ownerUid = uid;
      if (!license.ownerEmail) license.ownerEmail = email;
    } else {
      throw new Error("Unsupported license status: " + license.status);
    }

    license.updatedAt = now;
    sheet.getRange(rowIndex, 1, 1, HEADERS.length)
      .setValues([licenseToRow_(license)]);
    return license;
  } finally {
    lock.releaseLock();
  }
}

function updateStatus_(keyCode, status) {
  var sheet = getSheet_();
  var rowIndex = findRow_(sheet, keyCode);
  if (rowIndex < 0) {
    var notFound = new Error("not_found");
    notFound.code = "not_found";
    throw notFound;
  }
  var statusCol = HEADERS.indexOf("status") + 1;
  var updatedCol = HEADERS.indexOf("updatedAt") + 1;
  sheet.getRange(rowIndex, statusCol).setValue(status);
  sheet.getRange(rowIndex, updatedCol).setValue(Date.now());
}

function deleteLicense_(keyCode) {
  var sheet = getSheet_();
  var rowIndex = findRow_(sheet, keyCode);
  if (rowIndex < 0) {
    var notFound = new Error("not_found");
    notFound.code = "not_found";
    throw notFound;
  }
  sheet.deleteRow(rowIndex);
}

// ------------------------------------------------------------------
// Sheet helpers
// ------------------------------------------------------------------

function getSheet_() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sheet = ss.getSheetByName(SHEET_NAME);
  if (!sheet) {
    sheet = ss.insertSheet(SHEET_NAME);
  }
  if (sheet.getLastRow() === 0) {
    sheet.getRange(1, 1, 1, HEADERS.length).setValues([HEADERS]);
  }
  return sheet;
}

/** Returns the 1-based sheet row index for keyCode, or -1. */
function findRow_(sheet, keyCode) {
  if (!keyCode) return -1;
  var lastRow = sheet.getLastRow();
  if (lastRow < 2) return -1;
  var keys = sheet.getRange(2, 1, lastRow - 1, 1).getValues();
  for (var i = 0; i < keys.length; i++) {
    if (String(keys[i][0]).trim() === keyCode) return i + 2;
  }
  return -1;
}

function findLicense_(keyCode) {
  var sheet = getSheet_();
  var rowIndex = findRow_(sheet, String(keyCode || "").trim());
  if (rowIndex < 0) return null;
  var values = sheet.getRange(rowIndex, 1, 1, HEADERS.length).getValues()[0];
  return rowToLicense_(values);
}

function listLicenses_() {
  var sheet = getSheet_();
  var lastRow = sheet.getLastRow();
  if (lastRow < 2) return [];
  var rows = sheet.getRange(2, 1, lastRow - 1, HEADERS.length).getValues();
  return rows
    .filter(function (r) { return String(r[0]).trim() !== ""; })
    .map(rowToLicense_);
}

function rowToLicense_(row) {
  function str(i) { return row[i] == null ? "" : String(row[i]).trim(); }
  function num(i) {
    var n = Number(row[i]);
    return isNaN(n) ? 0 : n;
  }
  var devices = str(5)
    .split(",")
    .map(function (d) { return d.trim(); })
    .filter(function (d) { return d !== ""; });
  var keyCode = str(0);
  return {
    id: keyCode,
    keyCode: keyCode,
    plan: str(1),
    durationDays: num(2),
    status: str(3) || "unused",
    maxDevices: num(4) || 1,
    boundDeviceIds: devices,
    ownerUid: str(6),
    ownerEmail: str(7),
    createdByUid: str(8),
    expiresAtEpochMs: num(9),
    note: str(10) || null,
    createdAt: num(11) || null,
    updatedAt: num(12) || null
  };
}

function licenseToRow_(license) {
  return [
    license.keyCode,
    license.plan,
    license.durationDays,
    license.status,
    license.maxDevices,
    (license.boundDeviceIds || []).join(","),
    license.ownerUid,
    license.ownerEmail,
    license.createdByUid,
    license.expiresAtEpochMs,
    license.note || "",
    license.createdAt || 0,
    license.updatedAt || 0
  ];
}

// ------------------------------------------------------------------
// Misc helpers
// ------------------------------------------------------------------

function requireSecret(given, expected) {
  if (!expected || expected.indexOf("CHANGE_ME") === 0) {
    throw new Error("Server secret is not configured in Code.gs.");
  }
  if (!given || String(given) !== expected) {
    var err = new Error("unauthorized");
    err.code = "unauthorized";
    throw err;
  }
}

function json_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function error_(err) {
  if (err && err.code === "not_found") {
    return json_({ ok: false, error: "not_found" });
  }
  if (err && err.code === "unauthorized") {
    return json_({ ok: false, error: "unauthorized" });
  }
  return json_({ ok: false, error: String((err && err.message) || err) });
}
