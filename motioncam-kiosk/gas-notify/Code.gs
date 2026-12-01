/**
 * MotionCam Kiosk の警告を、このスクリプトを設置した本人の Gmail に送ります。
 * 設置手順は同じフォルダの README.md。宛先は常に自分（端末側からは変えられません）。
 */

// ★ 8文字以上の、自分で決めた合言葉に書き換える（カメラの設定「通知の合言葉」と同じにする）
const SECRET = 'ここを書き換える';

const DAILY_LIMIT = 20; // 1日に送る上限

function doPost(e) {
  const p = (e && e.parameter) || {};
  if (SECRET === 'ここを書き換える' || SECRET.length < 8 || p.secret !== SECRET) return reply('denied');
  const lock = LockService.getScriptLock();
  lock.waitLock(10000);
  try {
    const props = PropertiesService.getScriptProperties();
    const today = Utilities.formatDate(new Date(), 'Asia/Tokyo', 'yyyy-MM-dd');
    const count = props.getProperty('day') === today ? Number(props.getProperty('count')) : 0;
    if (count >= DAILY_LIMIT) return reply('limit');
    props.setProperties({ day: today, count: String(count + 1) });
  } finally {
    lock.releaseLock();
  }
  MailApp.sendEmail(Session.getEffectiveUser().getEmail(),
    '[MotionCam] ' + String(p.subject || '警告').slice(0, 100), String(p.body || '').slice(0, 2000));
  return reply('ok');
}

function reply(text) {
  return ContentService.createTextOutput(text);
}

/** 設置したときに一度実行して、メール送信を許可し、届くことを確かめる */
function testMail() {
  MailApp.sendEmail(Session.getEffectiveUser().getEmail(), '[MotionCam] テスト', 'このメールが届けば、送信の許可はできています。');
}
