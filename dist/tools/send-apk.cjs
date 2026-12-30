'use strict';
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const { randomBytes } = require('node:crypto');
const { pipeline } = require('node:stream');
const { execFile } = require('node:child_process');

const fileName = 'Shijia-0.4.4.apk';
const apk = path.resolve(__dirname, '..', fileName);
const size = fs.statSync(apk).size;
const ttl = 30 * 60 * 1000;
const ip = str => str.split('.').reduce((a, b) => (a << 8) | +b, 0);
function localInterface() {
  const candidates = Object.entries(os.networkInterfaces())
    .filter(([name]) => !/wsl|virtual|veth|vpn|vmware|hyper-v|vbox|tunnel|tailscale|docker|虚拟/i.test(name))
    .flatMap(([, entries]) => entries)
    .filter(a => !a.internal && a.family === 'IPv4' && a.netmask !== '0.0.0.0' &&
      /^(?:192\.168\.|10\.|172\.(?:1[6-9]|2[0-9]|3[01])\.)/.test(a.address));
  if (candidates.length !== 1) throw Error('未识别到唯一的局域网连接。请检查网线或 Wi-Fi，断开多余的虚拟网卡后再试。');
  return candidates[0];
}

function qr(url) {
  const lib = path.join(path.dirname(process.execPath), 'node_modules/npm/node_modules/qrcode-terminal/vendor/QRCode');
  const QR = require(lib);
  const code = new QR(-1, require(path.join(lib, 'QRErrorCorrectLevel')).M);
  code.addData(url);
  code.make();
  const n = code.getModuleCount();
  let d = '';
  for (let y = 0; y < n; y++) for (let x = 0; x < n; x++)
    if (code.isDark(y, x)) d += 'M' + x + ' ' + y + 'h1v1h-1z';
  return '<svg aria-label="下载二维码" xmlns="http://www.w3.org/2000/svg" viewBox="-4 -4 ' + (n+8) + ' ' + (n+8) +
    '" shape-rendering="crispEdges"><path d="' + d + '"/></svg>';
}

function page(body) {
  return '<!doctype html><html lang="zh-CN"><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">' +
    '<title>拾价 · 局域网传输</title><style>*{box-sizing:border-box}body{min-height:100svh;background:#f0f4fc;display:grid;place-items:center;margin:0;padding:20px;color:#16213f;font:16px/1.6 system-ui,"Microsoft YaHei",sans-serif}main{background:white;text-align:center;border-radius:24px;width:min(100%,470px);padding:34px 26px;box-shadow:0 12px 48px #28469310}b{color:#4549d9;font-size:15px}h1{font-size:28px;margin:10px 0}p{margin:10px 0;color:#4b5a78}svg{display:block;width:min(100%,320px);margin:0 auto}a{display:block;background:#4345e7;color:white;border-radius:14px;padding:14px 20px;text-decoration:none;font-weight:bold;margin:22px 0}small{display:block;color:#566681;font-size:14px;margin-top:14px;overflow-wrap:anywhere}</style><main>' +
    '<b>拾价 &nbsp; / &nbsp; 局域网传输</b>' + body + '</main></html>';
}
function share({ address, netmask }) {
  const token = '/' + randomBytes(18).toString('base64url');
  const route = token + '/' + fileName;
  const expires = Date.now() + ttl;
  const info = '<p>Android ARM64 &nbsp; · &nbsp; ' + (size / 1e9).toFixed(2) + ' GB</p>';
  let origin, desktop;
  const server = http.createServer((req, res) => {
    const remote = req.socket.remoteAddress;
    res.setHeader('Cache-Control', 'private, no-store');
    res.setHeader('Referrer-Policy', 'no-referrer');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Content-Security-Policy', "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'");
    const fail = status => {res.writeHead(status);res.end()};
    if (Date.now() >= expires || !remote || ((ip(remote) ^ ip(address)) & ip(netmask)) !== 0 ||
        'http://' + req.headers.host !== origin) return fail(404);
    if (req.method !== 'GET' && req.method !== 'HEAD') return fail(405);
    if (req.url === '/' && remote === address) {
      res.writeHead(200, {'Content-Type':'text/html; charset=utf-8'});
      return res.end(desktop);
    }
    if (req.url === token) {
      res.writeHead(200, {'Content-Type':'text/html; charset=utf-8'});
      return res.end(page('<h1>拾价 0.4.4</h1>' + info + '<a download="' + fileName + '" href="' + route + '">下载安装包</a>' +
        '<small>使用手机自带浏览器打开。下载期间请保持电脑开机，保留传输窗口。建议手机留出至少 5 GB 空间。</small>'));
    }
    if (req.url !== route) return fail(404);
    let start = 0, end = size-1;
    if (req.headers.range) {
      const match = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range);
      if (match && (match[1] || match[2])) {
        if (match[1]) {
          start = Number(match[1]);
          if (match[2]) end = Math.min(end,Number(match[2]));
        } else start = Math.max(0, size - Number(match[2]));
      } else start = size;
      if (start > end || start >= size) {
        res.setHeader('Content-Range','bytes */' + size);
        return fail(416);
      }
      res.setHeader('Content-Range','bytes ' + start + '-' + end + '/' + size);
    }
    res.writeHead(req.headers.range ? 206 : 200, {
      'Content-Type':'application/vnd.android.package-archive',
      'Content-Disposition':'attachment; filename="' + fileName + '"',
      'Content-Length':end-start+1, 'Accept-Ranges':'bytes'
    });
    if (req.method === 'HEAD') return res.end();
    console.log('正在传输 ' + fileName + '，请保持此窗口打开。');
    pipeline(fs.createReadStream(apk,{ start, end }),res, err => {
      if (err) console.log('传输中断，可以在手机上重试。');
      else if (end === size-1) console.log('已发送至文件末尾，请在手机确认下载完成。');
    });
  });
  server.setTimeout(120000);
  server.maxConnections = 10;
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0,address,() => {
      origin = 'http://' + address + ':' + server.address().port;
      const link = origin + token;
      const deadline = new Date(expires).toLocaleTimeString('zh-CN',{hour12:false});
      try {
        desktop = page('<h1>用手机扫码下载拾价</h1>' + info + qr(link) +
          '<p>手机请连同一路由器的 Wi-Fi<br>用系统相机扫码，在浏览器中打开</p>' +
          '<small>链接于 ' + deadline + ' 失效。关闭命令行窗口可提前停止分享。</small><small>' + link + '</small>');
      } catch (err) { server.close(); reject(err); return; }
      const timer = setTimeout(() => server.close(), ttl);
      server.once('close', () => clearTimeout(timer));
      resolve({server,origin,link});
    });
  });
}
module.exports = {share,localInterface};
if (require.main === module) {
  (async () => {
    const {origin} = await share(localInterface());
    console.log('请在电脑浏览器中查看二维码，若未自动弹出请打开 ' + origin);
    console.log('仅在可信局域网使用。有效期 30 分钟，关闭本窗口即可停止分享。');
    execFile('powershell.exe',['-NoProfile','-NonInteractive','-Command',"Start-Process '" + origin + "'"],
      {windowsHide:true},err => { if(err) console.log('请手动在电脑浏览器中打开上述地址。'); });
  })().catch(err => {console.error(err.message);process.exitCode=1;});
}
