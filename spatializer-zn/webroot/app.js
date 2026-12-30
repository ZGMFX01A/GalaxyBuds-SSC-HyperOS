'use strict';

// 轮询周期与提示停留时间（毫秒）。
const REFRESH_MS = 2500;
const TOAST_MS = 3200;
const LE_PROBE_TTL_MS = 6000;

// 编解码器索引映射与 SSC 档位配置（LC3 走 LE Audio 独立模式切换）。
const CODECS = new Map([[18, 'SSC'], [1, 'AAC'], [0, 'SBC']]);
const CODEC_OPTIONS = [
  { label: 'SSC', value: 'SSC', index: 18, detail: 'A2DP 高清' },
  { label: 'LC3', value: 'LC3', index: -1, detail: 'LE Audio' },
  { label: 'AAC', value: 'AAC', index: 1, detail: 'A2DP 兼容' },
  { label: 'SBC', value: 'SBC', index: 0, detail: 'A2DP 基础' }
];
const RATES = [96000, 48000];
const QUALITIES = ['自适应', '高音质', '均衡', '连接优先'];
const LEVELS = ['自动码率', '584 / 192k', '291 / 128k', '152 / 88k'];

// 设备侧固定路径与系统命令（paused 放在 audiohalservice.qti 可读的 vendor_audio 目录）。
const SNAPSHOT = '/data/user_de/0/com.android.bluetooth/files/ssc_status.json';
const PAUSED = '/data/vendor/audio/codecinjector_spatializer.paused';
const BT_MODE_DEX = '/data/adb/modules/codecinjector-spatializer/bin/bt_mode.dex';
const BT_MODE_CLASS = 'io.github.wxxsfxyzm.codecinjector.btmode.BtModeCli';
const PAUSE_CMD = 'touch ' + PAUSED + ' && chmod 644 ' + PAUSED + ' && chcon u:object_r:vendor_audio_data_file:s0 ' + PAUSED;
const RESUME_CMD = 'rm -f ' + PAUSED;
const RESTART_HAL = 'pid=$(pidof audiohalservice.qti); [ -n "$pid" ] && kill "$pid"';
const RESTART_BT = '(cmd bluetooth_manager disable || svc bluetooth disable) >/dev/null 2>&1; sleep 2; killall com.android.bluetooth 2>/dev/null || true; sleep 1; (cmd bluetooth_manager enable || svc bluetooth enable) >/dev/null 2>&1';
const BROADCAST = 'am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.';

// 日志分页与过滤规则。
const LOG_LINES = 200;
const TAGS = 'CodecInjector CodecInjectorZn CodecInjectorBuds CodecInjectorStatus CodecInjectorSettings CodecInjectorSecurity';
const CRASH = '崩溃检测';
const FILTERS = new Map([
  ['全部', /./],
  ['SSC 编码器', /CodecInjector(?:\s|:|\()/],
  ['Spatializer', /CodecInjectorZn/],
  ['Buds 头追', /CodecInjectorBuds/],
  [CRASH, /./]
]);

// 主页面记忆独立于日志分类；终端接近末尾时继续跟随新日志。
const PAGE_KEY = 'ssc.activePanel';
const LOG_BOTTOM_PX = 10;

// Root 采集结果分段标记。
const MARK = '___SSC_SECTION___';
const $ = id => document.getElementById(id);
const available = typeof window.ksu?.exec === 'function';
const state = {
  tab: '全部',
  paused: null,
  busy: false,
  reading: null,
  toast: null,
  lastControlReqId: '',
  lastControlResult: '',
  connected: false,
  leActive: false,
  leStatus: null,
  leStatusTs: 0,
  needLogs: false
};

// 构造在 system (uid 1000) 身份下调用 bt_mode.dex 的命令，兼容 A2DP / LE Audio 策略权限校验。
function btModeCmd(action) {
  return '[ -f ' + BT_MODE_DEX + ' ] || { echo \'{"ok":false,"error":"缺少 bt_mode.dex，请重新刷入最新版模块"}\'; exit 1; }; '
    + 'su 1000 -c "CLASSPATH=' + BT_MODE_DEX + ' app_process64 /system/bin ' + BT_MODE_CLASS + ' ' + action + '"';
}

// 兼容 SukiSU Ultra / KernelSU 回调式与 Promise 式两种 ksu.exec 桥接。
function exec(command) {
  return new Promise((resolve, reject) => {
    const name = 'ssc_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
    const cleanup = () => { delete window[name]; };
    window[name] = (errno, stdout, stderr) => {
      cleanup();
      resolve({ errno: Number(errno), stdout: stdout || '', stderr: stderr || '' });
    };
    try {
      const ret = window.ksu.exec(command, '{}', name);
      if (ret && typeof ret.then === 'function') {
        ret.then(val => {
          cleanup();
          if (typeof val === 'string') resolve({ errno: 0, stdout: val, stderr: '' });
          else resolve({ errno: Number(val?.errno ?? 0), stdout: val?.stdout || '', stderr: val?.stderr || '' });
        }).catch(err => {
          cleanup();
          reject(err);
        });
      }
    } catch (err) {
      cleanup();
      reject(err);
    }
  });
}

// 仅在退出码非零或出现明确异常时报错，避免系统命令的无害 stderr 警告误触发失败。
async function shell(command) {
  const { errno, stdout, stderr } = await exec(command);
  const fatal = /^(Error:|SecurityException:|java\.lang\.|Exception occurred)/m;
  if (errno !== 0 || fatal.test(stdout) || fatal.test(stderr)) {
    throw new Error((stderr || stdout || ('退出码 ' + errno)).trim());
  }
  return stdout;
}

// 合并单次 Root 调用采集全部状态，减少 fork 开销并保证首尾分段完整。
function collect(tab) {
  const parts = [
    '[ -r ' + SNAPSHOT + ' ] && cat ' + SNAPSHOT + ' 2>/dev/null || true',
    '[ -e ' + PAUSED + ' ] && echo paused || echo ready',
    'pid=$(pidof audiohalservice.qti 2>/dev/null); if [ -n "$pid" ] && grep -qF libcodecinjector_spatializer.so "/proc/$pid/maps" 2>/dev/null; then echo loaded; else echo unloaded; fi',
    "dumpsys audio 2>/dev/null | grep -E 'Spatializer status:|isSpatializerEnabled:|can spatialize media 5\\.1:|mActualHeadTrackingMode:' || true",
    "dumpsys bluetooth_manager 2>/dev/null | grep -E 'mCodecConfig:|Current Codec:|mA2dpOffloadEnabled:|State:|currentlyActiveGroupId:|mActiveAudioOutDevice:|activeState:' | head -n 50 || true",
    'logcat -d -s ' + TAGS + ' 2>/dev/null | tail -n ' + LOG_LINES + ' || true',
    (tab === CRASH && !$('tab-logs').hidden) ? "logcat -d 2>/dev/null | grep -iE 'Fatal signal|libspatializer_aosp_aidl_sve|audiohalservice' | tail -n " + LOG_LINES + ' || true' : ':'
  ];
  return ['echo begin', ...parts, 'echo end'].join("\nprintf '\\n" + MARK + "\\n'\n");
}

function field(source, label) {
  const prefix = label + ':';
  const line = source.split('\n').reverse().find(item => item.includes(prefix));
  return line ? line.split(prefix).pop().trim() : '';
}

function flagText(value) {
  if (value === 'true' || value === true || value === 1) return '开启';
  if (value === 'false' || value === false || value === 0) return '关闭';
  return value || '—';
}

function display(values) {
  for (const [id, value] of Object.entries(values)) {
    const el = $(id);
    if (el) el.textContent = value == null || value === '' ? '—' : String(value);
  }
}

function parseJsonLine(text) {
  const lines = String(text || '').trim().split('\n').reverse();
  for (const line of lines) {
    const t = line.trim();
    if (t.startsWith('{') && t.endsWith('}')) {
      try { return JSON.parse(t); } catch { /* 忽略非 JSON 调试行 */ }
    }
  }
  return null;
}

// 仅在 LE Audio 处于激活态且缓存过期时轻量查询一次真实 LC3 协商参数。
async function probeLeAudioIfNeeded(force) {
  const now = Date.now();
  if (!force && state.leStatus && (now - state.leStatusTs) < LE_PROBE_TTL_MS) {
    return state.leStatus;
  }
  try {
    const out = await shell(btModeCmd('status'));
    const parsed = parseJsonLine(out);
    if (parsed && parsed.ok) {
      state.leStatus = parsed;
      state.leStatusTs = Date.now();
      return parsed;
    }
  } catch {
    // 模块未刷入 bt_mode.dex 或查询失败时，退回 dumpsys 基础展示。
  }
  return state.leStatus;
}

// 以 dumpsys bluetooth_manager 作为蓝牙在线与连接真值，同时识别经典 A2DP 与 LE Audio (LC3)。
function resolveCodecState(data, bluetooth, leInfo) {
  const btState = field(bluetooth, 'State').toUpperCase();
  const btOff = btState === 'OFF' || btState === 'TURNING_OFF';

  const leOutDev = field(bluetooth, 'mActiveAudioOutDevice');
  const leGroup = Number(field(bluetooth, 'currentlyActiveGroupId') || -1);
  const leActive = !btOff && ((Boolean(leOutDev) && leOutDev !== 'null') || leGroup >= 0);

  if (leActive) {
    const rate = Number(leInfo?.lc3_sample_rate || 0);
    const bits = Number(leInfo?.lc3_bits || 0);
    const codec = (leInfo?.lc3_codec || 'LC3').toUpperCase();
    return {
      connected: true,
      leActive: true,
      streaming: Boolean(leInfo?.le_audio_connected),
      codec,
      rate,
      bits,
      snapshotFresh: false,
      validData: {},
      leOutDev,
      leGroup,
      leInfo
    };
  }

  const btCurrent = field(bluetooth, 'Current Codec');
  const btConfig = field(bluetooth, 'mCodecConfig');
  const btCodec = (btCurrent || btConfig).match(/\b(SSC|AAC|SBC|LDAC|APTX|LHDC)\b/i)?.[1]?.toUpperCase() || '';
  const btRate = Number(btConfig.match(/mSampleRate:0x[0-9a-f]+\((\d+)\)/i)?.[1] || 0);
  const btBits = Number(btConfig.match(/mBitsPerSample:0x[0-9a-f]+\((\d+)\)/i)?.[1] || 0);

  const snapshotFresh = Boolean(data.ts_ms) && (Date.now() - Number(data.ts_ms)) < 15000;
  const connected = !btOff && Boolean(btCodec);
  const validData = connected && snapshotFresh ? data : {};
  const codec = connected
    ? (btCodec || CODECS.get(validData.codec_type) || validData.codec_name || '未知')
    : '未连接';
  const rate = connected ? (btRate || validData.sample_rate || 0) : 0;
  const bits = connected ? (btBits || validData.bits_per_sample || (codec === 'SSC' ? 24 : 0)) : 0;
  const streaming = connected && snapshotFresh && validData.streaming === 1 && Number(validData.bitrate_bps) > 0;
  return { connected, leActive: false, streaming, codec, rate, bits, snapshotFresh, validData, leInfo: null };
}

function protocolTitle(codec, rate, leActive) {
  if (leActive) {
    return rate ? codec + ' · ' + (rate / 1000) + 'kHz' : codec + ' · LE Audio';
  }
  if (codec !== 'SSC') return codec;
  if (rate === 96000) return 'SSC UHQ · 96kHz';
  if (rate === 48000) return 'SSC · 48kHz';
  return 'SSC';
}

function renderBluetooth(data, bluetooth, leInfo) {
  const info = resolveCodecState(data, bluetooth, leInfo);
  state.connected = info.connected;
  state.leActive = info.leActive;

  const hero = $('heroCard');
  let tier = 'idle';
  if (info.connected) {
    if (info.leActive) tier = 'lc3';
    else if (info.codec === 'SSC' && info.rate === 96000) tier = 'uhq';
    else if (info.codec === 'SSC') tier = 'ssc';
    else tier = 'fallback';
  }
  hero.dataset.tier = tier;
  hero.classList.toggle('streaming', info.streaming);

  $('connection').classList.toggle('live', info.connected);
  $('connection').textContent = !info.connected ? '未连接' : info.leActive ? 'LE 已连接' : '已连接';

  if (info.leActive) {
    const le = info.leInfo || {};
    const count = Number(le.le_audio_connected_count || 0);
    const totalBps = Number(le.lc3_bitrate_bps || 0);
    const perEarBps = Number(le.lc3_per_ear_bitrate_bps || 0);
    const totalKbps = totalBps > 0 ? Math.round(totalBps / 1000) : 0;
    const perEarKbps = perEarBps > 0 ? Math.round(perEarBps / 1000) : 0;
    const maxKbps = 320;
    const midKbps = 160;
    const pct = totalKbps > 0 ? Math.min(100, Math.max(8, Math.round((totalKbps / maxKbps) * 100))) : 0;
    $('bitrateBar').style.width = pct + '%';
    $('meterMid').textContent = midKbps + ' kbps';
    $('meterMid').style.left = '50%';
    $('meterMax').textContent = maxKbps + ' kbps';
    $('streamState').textContent = count >= 2 ? 'LE Audio · 双耳在线' : count === 1 ? 'LE Audio · 单耳在线' : 'LE Audio 已激活';

    const fdMs = le.lc3_frame_duration_us ? (le.lc3_frame_duration_us / 1000) + ' ms' : '—';
    const octets = le.lc3_octets_per_frame ? le.lc3_octets_per_frame + ' B/帧' : '';
    const earDetail = perEarKbps > 0 && count >= 2
      ? totalKbps + ' kbps (' + perEarKbps + 'k × ' + count + ')'
      : totalKbps > 0 ? totalKbps + ' kbps' : 'LE Audio 就绪';

    display({
      badge: protocolTitle(info.codec, info.rate, true),
      device: le.target_name || 'LE Audio 蓝牙耳机',
      address: le.target_mac || info.leOutDev || 'LE Audio Active',
      timestamp: new Date().toLocaleTimeString(),
      bitrate: earDetail,
      format: info.rate ? (info.rate / 1000) + ' kHz / ' + (info.bits || '—') + ' bit' : '待播放协商',
      qualityLabel: 'LC3 帧长 / 帧大小',
      quality: octets ? fdMs + ' · ' + octets : fdMs,
      framesLabel: 'LE Audio 在线耳机',
      frames: count > 0 ? count + ' 只（独立 CIS）' : '已激活',
      linkLabel: 'CSIP 音频组',
      link: 'Group ' + (le.group_id >= 0 ? le.group_id : info.leGroup),
      offload: flagText(field(bluetooth, 'mA2dpOffloadEnabled')),
      preferenceLabel: '当前音频模式',
      preference: 'LE Audio (LC3)',
      negotiation: bluetooth.trim() || '暂无协商信息'
    });

    select('codec', 'LC3');
    select('rate', null);
    select('mode', null);
    select('spatial', null);
    return;
  }

  $('streamState').textContent = !info.connected ? '未连接'
    : info.streaming ? '实时编码中' : '已连接 · 待机';

  const d = info.validData;
  const bps = info.streaming ? Number(d.bitrate_bps || 0) : 0;
  const maxKbps = info.rate === 96000 ? 584 : 192;
  const midKbps = info.rate === 96000 ? 291 : 128;
  const kbps = bps > 0 ? Math.round(bps / 1000) : 0;
  const pct = kbps > 0 ? Math.min(100, Math.max(6, Math.round((kbps / maxKbps) * 100))) : 0;
  $('bitrateBar').style.width = pct + '%';
  $('meterMid').textContent = midKbps + ' kbps';
  $('meterMid').style.left = ((midKbps / maxKbps) * 100).toFixed(1) + '%';
  $('meterMax').textContent = maxKbps + ' kbps';

  const linkText = d.mtu
    ? d.mtu + ' B · ' + (d.is_edr ? (d.supports_3mbps ? 'EDR 3M' : 'EDR 2M') : 'BR')
    : '—';

  display({
    badge: protocolTitle(info.codec, info.rate, false),
    device: info.connected ? (d.device_name || '已连接蓝牙音频设备') : '未连接蓝牙耳机',
    address: info.connected ? (d.device_address || '蓝牙 A2DP 活动') : '请打开蓝牙并连接 Galaxy Buds4 Pro',
    timestamp: data.ts_ms ? new Date(data.ts_ms).toLocaleTimeString() : '',
    bitrate: !info.connected ? '—' : kbps > 0 ? kbps + ' kbps' : '待机 / 未播放',
    format: info.rate ? (info.rate / 1000) + ' kHz / ' + (info.bits || '—') + ' bit' : '—',
    qualityLabel: 'SSC 码率档位',
    quality: info.codec === 'SSC' ? (QUALITIES[d.quality_mode] || '—') : '—',
    framesLabel: '已编码帧 / 入队包',
    frames: d.encoded_frames == null ? '—' : d.encoded_frames + ' / ' + (d.enqueued_packets ?? 0),
    linkLabel: 'A2DP MTU / 链路',
    link: linkText,
    offload: flagText(field(bluetooth, 'mA2dpOffloadEnabled')),
    preferenceLabel: 'UHQ 设备偏好',
    preference: d.uhq_preferred == null ? '—' : d.uhq_preferred ? 'UHQ 96kHz' : '标准 48kHz',
    negotiation: bluetooth.trim() || '暂无协商信息'
  });

  select('codec', info.connected ? info.codec : null);
  select('rate', info.codec === 'SSC' ? info.rate : null);
  select('mode', info.codec === 'SSC' ? d.quality_mode : null);
  select('spatial', info.connected ? d.spatial_enabled : null);
}

// 解析 Buds 实时头追角度；限定当前连接会话，遇到断开/重连边界或关闭事件即停止回溯旧姿态。
function parseTracking(logs, connected) {
  const lines = logs.split('\n').reverse();
  const fwdLine = lines.find(l => /CodecInjectorZn.*head_tracking_forwarded.*count=\d+/.test(l));
  const count = fwdLine?.match(/count=(\d+)/)?.[1] || '0';
  if (!connected) return { yaw: null, pitch: null, count };
  for (const l of lines) {
    if (/CodecInjectorBuds.*(head_tracking\s+enabled=false|send_failed|socket_tracked)/i.test(l)) {
      return { yaw: null, pitch: null, count };
    }
    if (/CodecInjectorBuds.*yaw(?:\s+deg)?[=:].*pitch[=:]/i.test(l)) {
      const match = l.match(/yaw(?:\s+deg)?[=:]\s*([+-]?[\d.]+).*pitch[=:]\s*([+-]?[\d.]+)/i);
      if (match) return { yaw: Number(match[1]), pitch: Number(match[2]), count };
    }
  }
  return { yaw: null, pitch: null, count };
}

function updateCompass(yaw, pitch) {
  const needle = $('compassNeedle');
  const dot = $('pitchDot');
  if (yaw == null || pitch == null || Number.isNaN(yaw) || Number.isNaN(pitch)) {
    needle.setAttribute('transform', 'rotate(0 60 60)');
    dot.setAttribute('cy', '60');
    return;
  }
  // HeadYaw 约定正值为向左转，SVG rotate 正值为顺时针，因此取反以对齐真实左右方向。
  const clampedYaw = Math.max(-180, Math.min(180, yaw));
  const clampedPitch = Math.max(-45, Math.min(45, pitch));
  needle.setAttribute('transform', 'rotate(' + (-clampedYaw).toFixed(1) + ' 60 60)');
  dot.setAttribute('cy', (60 - (clampedPitch / 45) * 24).toFixed(1));
}

function renderSpatial(data, sections) {
  const { paused, loaded, audio, logs } = sections;
  state.paused = paused.trim() === 'paused';
  const injected = loaded.trim() === 'loaded';

  $('nav-spatial').classList.toggle('attention', state.paused || !injected);
  $('pausedBanner').hidden = !state.paused;
  $('pause').textContent = (state.paused ? '恢复' : '暂停') + ' Spatializer 模块';

  const badge = $('injectionBadge');
  badge.className = 'status-tag ' + (state.paused ? 'warn' : injected ? 'ok' : 'warn');
  badge.textContent = state.paused ? '已暂停' : injected ? 'HAL 已注入' : '未加载';

  const t = parseTracking(logs, state.connected && !state.leActive);
  updateCompass(t.yaw, t.pitch);

  const sysSpatialOn = field(audio, 'isSpatializerEnabled') === 'true'
    && field(audio, 'can spatialize media 5.1') === 'true';
  let dolbyText = '—';
  if (data.dolby_running != null) {
    if (!data.dolby_running) dolbyText = '未启动';
    else dolbyText = sysSpatialOn ? '仅转发头追（系统空间音频已接管）' : '本地杜比会话已就绪';
  }

  display({
    injection: state.paused ? (injected ? '已暂停（当前仍驻留）' : '已暂停') : injected ? '正常驻留' : '未加载',
    route: flagText(field(audio, 'can spatialize media 5.1')),
    status: field(audio, 'Spatializer status') || '—',
    enabled: flagText(field(audio, 'isSpatializerEnabled')),
    dolby: dolbyText,
    tracking: field(audio, 'mActualHeadTrackingMode') || '—',
    pose: !state.connected || state.leActive ? '头追未激活' : t.yaw == null ? '等待头追数据' : t.yaw.toFixed(1) + '° / ' + t.pitch.toFixed(1) + '°',
    count: t.count
  });
}

// 隐藏面板没有可测高度，保留原有内容和滚动位置，回到前台再判断跟随状态。
function renderLogs(source, tab) {
  if ($('tab-logs').hidden) return;
  const box = $('logs');
  const atBottom = box.scrollTop + box.clientHeight >= box.scrollHeight - LOG_BOTTOM_PX;
  const re = FILTERS.get(tab) || /./;
  const lines = source.split('\n').filter(line => line.trim() && re.test(line));
  box.textContent = lines.join('\n') || '暂无相关日志';
  if (atBottom) box.scrollTop = box.scrollHeight;
  $('copy').disabled = !lines.length;
}

async function sample(tab) {
  const output = await shell(collect(tab));
  const segs = output.split('\n' + MARK + '\n');
  if (segs.length < 9 || segs[0].trim() !== 'begin' || segs[8].trim() !== 'end') {
    throw new Error('状态采集分段不完整');
  }
  const [, json, paused, loaded, audio, bluetooth, logs, crashes] = segs;
  let data = {};
  let msg = '';
  if (json.trim()) {
    try {
      const parsed = JSON.parse(json);
      if (parsed && typeof parsed === 'object') {
        data = parsed;
        state.lastControlReqId = String(parsed.last_control_req_id || '');
        state.lastControlResult = String(parsed.last_control_result || '');
      }
    } catch (err) {
      msg = 'SSC 快照正在写入中（' + err.message + '），稍后自动更新。';
    }
  } else {
    msg = '未检测到新版 SSC 快照文件，当前仅展示系统蓝牙协商信息（请确认已安装定制版 APK 并启用 LSPosed）。';
  }

  const leOutDev = field(bluetooth, 'mActiveAudioOutDevice');
  const leGroup = Number(field(bluetooth, 'currentlyActiveGroupId') || -1);
  const isLe = (Boolean(leOutDev) && leOutDev !== 'null') || leGroup >= 0;
  const leInfo = isLe ? await probeLeAudioIfNeeded(false) : null;
  if (!isLe) {
    state.leStatus = null;
    state.leStatusTs = 0;
  }

  renderBluetooth(data, bluetooth, leInfo);
  renderSpatial(data, { paused, loaded, audio, logs });
  if (tab === state.tab) renderLogs(tab === CRASH ? crashes : logs, tab);
  $('notice').hidden = !msg;
  $('notice').textContent = msg;
}

async function refresh() {
  if (state.busy || !available || state.reading) return state.reading;
  const tab = state.tab;
  $('refresh').disabled = $('readLogs').disabled = true;
  state.reading = sample(tab).catch(err => {
    $('connection').classList.remove('live');
    $('connection').textContent = '读取失败';
    $('notice').hidden = false;
    $('notice').textContent = String(err);
  });
  await state.reading;
  state.reading = null;
  lock(state.busy);
  if (tab !== state.tab || state.needLogs) {
    state.needLogs = false;
    return refresh();
  }
}

function lock(busy) {
  const disabled = busy || !available;
  document.querySelectorAll('#controls button, #resume, #refresh, #readLogs').forEach(btn => {
    btn.disabled = disabled;
  });
  $('pause').disabled = disabled || state.paused === null;
}

function toast(message) {
  clearTimeout(state.toast);
  const el = $('toast');
  el.textContent = message;
  el.hidden = false;
  state.toast = setTimeout(() => { el.hidden = true; }, TOAST_MS);
}

// 强制切换至 LE Audio (LC3)：通过 bt_mode.dex 禁用 Classic 音频并原子拉起 CSIP 双耳组。
async function switchToLc3() {
  if (state.busy) return;
  state.busy = true;
  lock(true);
  toast('正在强制切到 LC3（LE Audio），请稍候 2～4 秒…');
  try {
    await state.reading;
    const { stdout, stderr } = await exec(btModeCmd('to-lc3'));
    const res = parseJsonLine(stdout);
    if (!res) throw new Error((stderr || stdout || '未返回切换结果').trim());
    if (!res.ok) throw new Error(res.error || 'LC3 切换失败');
    state.leStatus = res;
    state.leStatusTs = Date.now();
    const rateTxt = res.lc3_sample_rate ? (res.lc3_sample_rate / 1000) + 'kHz' : 'LE Audio';
    const kbps = res.lc3_bitrate_bps ? ' / ' + Math.round(res.lc3_bitrate_bps / 1000) + ' kbps' : '';
    toast('已切到 LC3 · ' + rateTxt + kbps);
  } catch (err) {
    toast('切到 LC3 失败：' + err.message);
  } finally {
    state.busy = false;
    lock(false);
    setTimeout(refresh, 400);
  }
}

// 从 LC3 切回经典 A2DP，并在需要时继续发送目标 A2DP 编码器广播（SSC / AAC / SBC）。
async function switchToA2dpCodec(btn, label, index) {
  if (!state.leActive) {
    return run(btn, BROADCAST + 'SELECT_CODEC --ei index ' + index, '切换 ' + label, true);
  }
  if (state.busy) return;
  state.busy = true;
  lock(true);
  toast('正在从 LC3 切回经典 A2DP (' + label + ')…');
  let switched = false;
  try {
    await state.reading;
    const { stdout, stderr } = await exec(btModeCmd('to-a2dp'));
    const res = parseJsonLine(stdout);
    if (!res) throw new Error((stderr || stdout || '未返回切换结果').trim());
    if (!res.ok) throw new Error(res.error || '切回 A2DP 失败');
    state.leStatus = null;
    state.leStatusTs = 0;
    switched = true;
  } catch (err) {
    toast('切回 A2DP 失败：' + err.message);
  } finally {
    state.busy = false;
    lock(false);
  }
  if (switched) {
    await new Promise(r => setTimeout(r, 700));
    return run(btn, BROADCAST + 'SELECT_CODEC --ei index ' + index, '切换 ' + label, true);
  }
  setTimeout(refresh, 400);
}

async function run(button, command, labelOverride, isBroadcast = false) {
  if (state.busy) return;
  state.busy = true;
  lock(true);
  const label = labelOverride || button.textContent.trim();
  const reqId = isBroadcast ? ('r' + Date.now() + '_' + Math.random().toString(36).slice(2, 6)) : '';
  const finalCmd = isBroadcast ? (command + ' --es req_id ' + reqId) : command;
  toast(label + ' · 请求发送中…');
  let sentOk = false;
  try {
    await state.reading;
    await shell(finalCmd);
    sentOk = true;
    toast(label + (isBroadcast ? ' · 请求已发送，等待蓝牙回执…' : ' · 已执行'));
  } catch (err) {
    toast(label + ' 失败：' + err.message);
  } finally {
    state.busy = false;
    lock(false);
    if (isBroadcast && sentOk) {
      let confirmed = false;
      for (let i = 0; i < 6; i++) {
        await new Promise(r => setTimeout(r, 250));
        await refresh();
        if (state.lastControlReqId === reqId) {
          confirmed = true;
          const res = state.lastControlResult;
          if (res.startsWith('error:')) toast(label + ' 未生效：' + res.slice(6));
          else if (res === 'saved_pref_not_ssc') toast('已保存 UHQ 偏好（当前非 SSC，切回 SSC 后生效）');
          else toast(label + ' · 已确认生效');
          break;
        }
      }
      if (!confirmed) toast(label + ' · 请求已发送但回执超时，请检查日志');
    } else {
      setTimeout(refresh, 350);
    }
  }
}

function select(group, value) {
  for (const btn of $(group).children) {
    btn.setAttribute('aria-pressed', String(value != null && btn.value === String(value)));
  }
}

function option(group, item, handler) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.value = String(item.value);
  btn.textContent = item.label;
  if (item.detail) {
    const small = document.createElement('small');
    small.textContent = item.detail;
    btn.append(small);
  }
  btn.onclick = () => handler(btn);
  $(group).append(btn);
}

function setupControls() {
  CODEC_OPTIONS.forEach(item => option('codec', item, btn => {
    if (item.value === 'LC3') return switchToLc3();
    return switchToA2dpCodec(btn, item.label, item.index);
  }));
  RATES.forEach(rate => option('rate', {
    value: rate,
    label: rate === 96000 ? 'SSC UHQ' : 'SSC 标准',
    detail: (rate / 1000) + 'kHz / 24-bit'
  }, btn => run(btn, BROADCAST + 'SET_UHQ --ez enabled ' + (rate === 96000), rate === 96000 ? '切换 UHQ 96kHz' : '切换标准 48kHz', true)));
  QUALITIES.forEach((label, mode) => option('mode', { label, value: mode, detail: LEVELS[mode] },
    btn => run(btn, BROADCAST + 'SET_QUALITY --ei mode ' + mode, '码率：' + label, true)));
  [1, 0].forEach(val => option('spatial', { value: val, label: val ? '开启 360 音频' : '关闭 360 音频' },
    btn => run(btn, BROADCAST + (val ? 'SPATIAL_ON' : 'SPATIAL_OFF'), null, true)));

  $('forceLc3').onclick = () => switchToLc3();
  $('query').onclick = () => run($('query'), BROADCAST + 'QUERY_STATUS', '强制刷新状态', true);
  $('bluetooth').onclick = () => run($('bluetooth'), RESTART_BT);
  $('hal').onclick = () => run($('hal'), RESTART_HAL);
  $('pause').onclick = () => run($('pause'), state.paused ? RESUME_CMD : PAUSE_CMD);
  $('resume').onclick = () => run($('resume'), RESUME_CMD + ' && ' + RESTART_HAL, '恢复并重启音频 HAL');
}

async function copyLogs() {
  const text = $('logs').textContent;
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    const area = document.createElement('textarea');
    area.value = text;
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.append(area);
    try {
      area.select();
      if (!document.execCommand('copy')) throw new Error('系统拒绝剪贴板写入');
    } catch (err) {
      return toast(err.message + '，请长按手动复制');
    } finally {
      area.remove();
    }
  }
  toast('日志已复制到剪贴板');
}

// 仅允许恢复导航中已声明的面板。
function showPage(tabs, active) {
  for (const tab of tabs) {
    const selected = tab === active;
    tab.setAttribute('aria-selected', String(selected));
    tab.tabIndex = selected ? 0 : -1;
    $(tab.getAttribute('aria-controls')).hidden = !selected;
  }
}

// 主导航切换不改变日志分类；进入日志页时即使关闭轮询或正在采集中也保证立刻渲染日志。
function switchPage(tabs, active) {
  if (active.getAttribute('aria-selected') === 'true') return;
  showPage(tabs, active);
  window.scrollTo({ top: 0, behavior: 'instant' });
  const page = active.getAttribute('aria-controls');
  if (page === 'tab-logs') {
    if (state.reading) state.needLogs = true;
    else refresh();
  }
  try {
    sessionStorage.setItem(PAGE_KEY, page);
  } catch {
    // WebView 禁用 sessionStorage 时静默降级，不弹 Toast 干扰切换体验。
  }
}

// 方向键循环切页，Home / End 直达首尾并同步键盘焦点。
function navigateTabs(event, tabs, index) {
  const targets = {
    ArrowLeft: (index + tabs.length - 1) % tabs.length,
    ArrowRight: (index + 1) % tabs.length,
    Home: 0,
    End: tabs.length - 1
  };
  if (!Object.hasOwn(targets, event.key)) return;
  event.preventDefault();
  const next = tabs[targets[event.key]];
  next.focus({ preventScroll: true });
  switchPage(tabs, next);
}

// 首次状态采集由 start 统一发起，恢复日志页时不重复读取。
function setupNavigation() {
  const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
  tabs.forEach((tab, index) => {
    tab.onclick = () => switchPage(tabs, tab);
    tab.onkeydown = event => navigateTabs(event, tabs, index);
  });
  try {
    const saved = sessionStorage.getItem(PAGE_KEY);
    const active = tabs.find(tab => tab.getAttribute('aria-controls') === saved);
    if (active) showPage(tabs, active);
  } catch {
    // 宿主禁用 sessionStorage 时静默保留默认首页。
  }
}

function start() {
  setupNavigation();
  setupControls();
  for (const label of FILTERS.keys()) {
    option('tabs', { label, value: label }, () => {
      state.tab = label;
      select('tabs', label);
      $('logs').textContent = '正在读取…';
      $('copy').disabled = true;
      refresh();
    });
  }
  select('tabs', state.tab);
  lock(false);
  $('copy').disabled = true;

  if (!available) {
    $('auto').checked = false;
    $('auto').disabled = true;
    for (const btn of $('tabs').children) btn.disabled = true;
    $('notice').hidden = false;
    $('notice').textContent = '当前为浏览器预览模式，请在 SukiSU Ultra 模块页点击「打开」以读取实机状态并控制。';
    $('connection').textContent = '预览模式';
    $('logs').textContent = '预览模式下无法读取实机日志';
    return;
  }

  $('copy').onclick = copyLogs;
  $('refresh').onclick = $('readLogs').onclick = refresh;
  const poll = () => { if ($('auto').checked && !document.hidden) refresh(); };
  $('auto').onchange = poll;
  document.addEventListener('visibilitychange', poll);
  setInterval(poll, REFRESH_MS);
  refresh();
}

start();
