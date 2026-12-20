// 자동 업데이트 (Windows 설치본)
//
// GitHub Releases 의 "최신 릴리스"에 함께 올린 latest.yml 을 보고, 지금보다 새 버전이면 설치 파일을
// 뒤에서 받아 둡니다. 다 받으면 위젯을 쓰고 있지 않은 틈에 조용히 설치하고 다시 띄웁니다.
// (주소는 package.json 의 build.publish — 릴리스할 때 latest.yml 을 꼭 같이 올려야 합니다. docs/RELEASE.md)
//
// 실패해도 위젯은 그대로 돌아가야 합니다. 여기서 나는 오류는 기록만 하고 삼킵니다.
const { app } = require("electron");

const FIRST_CHECK_MS = 30 * 1000;
const CHECK_EVERY_MS = 6 * 60 * 60 * 1000;
const IDLE_POLL_MS = 30 * 1000;

/**
 * @param isBusy   지금 설치하면 방해가 되는지 (위젯에 글을 쓰는 중, 파일을 주고받는 중)
 * @param onState  상태가 바뀔 때마다 불립니다. 트레이 메뉴에 보여 주는 데 씁니다.
 * @returns { check(), installNow(), state() } — 개발 실행이나 Windows 가 아니면 null
 */
function start({ isBusy = () => false, onState = () => {} } = {}) {
  if (!app.isPackaged || process.platform !== "win32") return null;

  let autoUpdater;
  try {
    ({ autoUpdater } = require("electron-updater"));
  } catch (err) {
    console.error("업데이트 모듈을 불러오지 못했습니다", err);
    return null;
  }

  // kind: idle | checking | downloading | ready | latest | error
  let state = { kind: "idle" };
  const setState = (next) => {
    state = next;
    try { onState(state); } catch (err) { console.error(err); }
  };

  autoUpdater.autoDownload = true;
  // 설치하지 못한 채 위젯을 끄면(종료·PC 끄기) 그때 설치합니다.
  autoUpdater.autoInstallOnAppQuit = true;
  // 설치 파일 이름이 버전마다 같아서(post-it-desktop-setup.exe) 바뀐 부분만 받기는 쓸 수 없습니다.
  autoUpdater.disableDifferentialDownload = true;
  autoUpdater.logger = console;

  autoUpdater.on("checking-for-update", () => setState({ kind: "checking" }));
  autoUpdater.on("update-available", (info) => setState({ kind: "downloading", version: info.version, percent: 0 }));
  autoUpdater.on("update-not-available", () => setState({ kind: "latest" }));
  autoUpdater.on("download-progress", (p) => {
    if (state.kind === "downloading") setState({ ...state, percent: Math.round(p.percent || 0) });
  });
  autoUpdater.on("error", (err) => {
    console.error("업데이트 실패", err);
    // 받아 둔 것이 있으면 그 상태를 지키고, 아니면 다음 확인 때 다시 해 봅니다.
    if (state.kind !== "ready") setState({ kind: "error" });
  });

  let idleTimer = null;
  const installNow = () => {
    if (state.kind !== "ready") return false;
    clearInterval(idleTimer);
    // 조용히 설치하고(true), 끝나면 다시 띄웁니다(true). 다시 뜰 때는 --updated 가 붙어 옵니다.
    autoUpdater.quitAndInstall(true, true);
    return true;
  };
  autoUpdater.on("update-downloaded", (info) => {
    setState({ kind: "ready", version: info.version });
    clearInterval(idleTimer);
    idleTimer = setInterval(() => { if (!isBusy()) installNow(); }, IDLE_POLL_MS);
  });

  const check = () => {
    if (state.kind === "checking" || state.kind === "downloading" || state.kind === "ready") return;
    autoUpdater.checkForUpdates().catch((err) => console.error("업데이트 확인 실패", err));
  };
  setTimeout(check, FIRST_CHECK_MS);
  setInterval(check, CHECK_EVERY_MS);

  return { check, installNow, state: () => state };
}

module.exports = { start };
