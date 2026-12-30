using System;
using System.Globalization;
using System.Net;
using System.Text;

namespace LanDrop
{
    internal static class PhonePage
    {
        private static readonly string[] Units = { "B", "KB", "MB", "GB", "TB", "PB", "EB" };

        private static string Size(decimal bytes)
        {
            int unit = 0;
            while (bytes >= 1000m && unit < Units.Length - 1)
            {
                bytes /= 1000m;
                unit++;
            }
            return bytes.ToString("0.##", CultureInfo.InvariantCulture) + " " + Units[unit];
        }

        private static string Extension(string name)
        {
            int dot = name.LastIndexOf('.');
            if (dot <= 0 || dot == name.Length - 1 || name.Length - dot > 9) return "";
            string extension = name.Substring(dot + 1).ToUpperInvariant();
            foreach (char c in extension)
                if (!(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9')) return "";
            return extension;
        }

        private static string FileIcon(string extension)
        {
            string paths;
            switch (extension)
            {
                case "APK": case "APKS": case "XAPK":
                    paths = "<path d='m12 2 9 5v10l-9 5-9-5V7zM3 7l9 5 9-5m-9 5v10M7.5 4.5l9 5v3'/>";
                    break;
                case "JPG": case "JPEG": case "GIF": case "PNG": case "HEIC": case "WEBP": case "AVIF":
                    paths = "<rect x='2.5' y='3' width='19' height='18' rx='3'/><circle cx='8.5' cy='9' r='2'/><path d='m3 17 4-3.5 3.5 3 5.5-6 5.5 5.5'/>";
                    break;
                case "ZIP": case "RAR": case "7Z": case "TAR": case "GZ":
                    paths = "<rect x='2' y='3' width='20' height='5' rx='1.5'/><path d='M4 8v10a3 3 0 0 0 3 3h10a3 3 0 0 0 3-3V8M9 13h6'/>";
                    break;
                case "MP4": case "MKV": case "MOV": case "AVI": case "WEBM":
                    paths = "<rect x='2' y='4' width='20' height='16' rx='3'/><path d='m10 9 5 3-5 3z'/>";
                    break;
                case "MP3": case "M4A": case "WAV": case "FLAC": case "OGG":
                    paths = "<path d='M9 17V5l11-2v12M9 9l11-2'/><ellipse cx='6' cy='17.5' rx='3' ry='2.5'/><ellipse cx='17' cy='15.5' rx='3' ry='2.5'/>";
                    break;
                default:
                    paths = "<path d='M14 2H7a3 3 0 0 0-3 3v14a3 3 0 0 0 3 3h10a3 3 0 0 0 3-3V8zM14 2v6h6M8 12h8M8 16h5'/>";
                    break;
            }
            return "<svg aria-hidden='true' viewBox='0 0 24 24'>" + paths + "</svg>";
        }

        internal static string Render(string[] names, long[] sizes, string basePath)
        {
            if (names == null || sizes == null || names.Length != sizes.Length)
                throw new ArgumentException("文件名与文件大小必须一一对应。");
            if (string.IsNullOrEmpty(basePath) || !basePath.StartsWith("/", StringComparison.Ordinal)
                || !basePath.EndsWith("/", StringComparison.Ordinal) || basePath.StartsWith("//", StringComparison.Ordinal)
                || basePath.IndexOfAny(new[] { '\\', '?', '#', '\r', '\n', '\t' }) >= 0)
                throw new ArgumentException("需要本机的绝对路径。", "basePath");

            decimal total = 0;
            foreach (long bytes in sizes)
            {
                if (bytes < 0) throw new ArgumentOutOfRangeException("sizes");
                total += bytes;
            }
            var html = new StringBuilder(Head);
            bool single = names.Length == 1;
            if (names.Length == 0)
                return html.Append("<main class='card solo'><h1>暂无可下载的文件</h1></main></div></body></html>").ToString();

            if (single)
                html.Append("<main class='card solo'>").Append(Artwork);
            else
                html.Append("<main class='multiple'><h1>接收文件</h1><p class='count'>")
                    .Append(names.Length.ToString(CultureInfo.InvariantCulture)).Append(" 个文件 · ")
                    .Append(Size(total)).Append("</p><ul class='card'>");

            for (int i = 0; i < names.Length; i++)
            {
                string index = i.ToString(CultureInfo.InvariantCulture);
                string name = string.IsNullOrEmpty(names[i]) ? "未命名文件" : names[i];
                string escaped = WebUtility.HtmlEncode(name);
                string extension = Extension(name);
                if (!single)
                    html.Append("<li><span class='tile'>").Append(FileIcon(extension))
                        .Append("</span><div class='info'>");
                html.Append(single ? "<h1" : "<h2").Append(" class='filename' id='file-").Append(index)
                    .Append("'><bdi>").Append(escaped).Append("</bdi>").Append(single ? "</h1>" : "</h2>");
                html.Append("<p class='size'>");
                if (single && extension.Length > 0)
                    html.Append(extension).Append("<span class='dot' aria-hidden='true'></span>");
                html.Append(Size(sizes[i])).Append("</p>");
                if (!single) html.Append("</div>");
                html.Append("<a href=\"").Append(WebUtility.HtmlEncode(basePath)).Append(index)
                    .Append("\" download=\"").Append(escaped).Append("\" aria-describedby='file-").Append(index)
                    .Append("'>").Append(DownloadIcon).Append(single ? "下载文件" : "下载").Append("</a>");
                if (!single) html.Append("</li>");
            }
            if (!single) html.Append("</ul>");
            return html.Append(Foot).ToString();
        }

        private const string DownloadIcon = @"<svg aria-hidden='true' viewBox='0 0 24 24'>
<path d='M12 3v12m-5-5 5 5 5-5M4 15v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3'/></svg>";

        private const string Artwork = @"<svg aria-hidden='true' class='art' viewBox='0 0 174 142'>
<circle cx='87' cy='71' r='67' fill='#edf3ff'/>
<g stroke='#8db0ff' stroke-width='2'><path d='M22 36h10m-5-5v10m115 57h8m-4-4v8'/>
<circle cx='147' cy='29' r='2.6'/><circle cx='28' cy='106' r='2' fill='#8db0ff'/></g>
<rect x='47' y='26' width='68' height='90' rx='10' transform='rotate(-11 81 71)' fill='#c9dbff'/>
<path d='M64 19h35l24 24v61a10 10 0 0 1-10 10H64a10 10 0 0 1-10-10V29a10 10 0 0 1 10-10Z'
 fill='white' stroke='#376be5' stroke-width='2.6'/>
<path d='M99 20v16a7 7 0 0 0 7 7h16Z' fill='#dce8ff' stroke='#376be5' stroke-width='2.6'/>
<path d='M70 57h35M70 70h35M70 83h19' stroke='#a0bcfa' stroke-width='4'/>
<circle cx='117' cy='104' r='23' fill='#245cdf' stroke='white' stroke-width='3.5'/>
<path d='M117 93v20m-8-8 8 8 8-8' stroke='white' stroke-width='3.2'/></svg>";

        private const string Head = @"<!doctype html>
<html lang='zh-CN'><head>
<meta charset='utf-8'>
<meta name='viewport' content='width=device-width,initial-scale=1,viewport-fit=cover'>
<meta name='referrer' content='no-referrer'>
<meta name='robots' content='noindex,nofollow'>
<meta http-equiv='Content-Security-Policy' content=""default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"">
<title>轻传 · 接收文件</title>
<style>
*{box-sizing:border-box}
body,h1,h2,p,ul{margin:0;padding:0}
body{color:#152541;background:#F4F7FC;font:16px/1.5 -apple-system,BlinkMacSystemFont,'PingFang SC','Segoe UI','Microsoft YaHei',sans-serif;-webkit-text-size-adjust:100%}
.shell{max-width:612px;min-height:100vh;min-height:100svh;margin:auto;display:flex;flex-direction:column;
 padding:24px 20px 32px;padding:max(24px,env(safe-area-inset-top)) max(20px,env(safe-area-inset-right)) max(32px,env(safe-area-inset-bottom)) max(20px,env(safe-area-inset-left))}
header,.brand,.network,.tile,li,a,footer{display:flex;align-items:center}
header{justify-content:space-between;margin:0 3px 32px}
.brand{gap:10px;font-size:21px;letter-spacing:.04em;font-weight:750}
svg{display:block;width:22px;height:22px;flex:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round;fill:none}
.brand svg{width:36px;height:36px;stroke:none}
.network{gap:6px;font-size:13px;color:#586b88}
.network svg{width:17px;height:17px;color:#245CDF}
main{width:100%;flex:none}
.card{background:white;border:1px solid #e5ecf7;border-radius:26px;box-shadow:0 12px 36px rgba(37,70,129,.055)}
.solo{max-width:480px;align-self:center;margin-top:auto;text-align:center;padding:38px 24px 26px}
.art{width:162px;height:auto;margin:0 auto 23px;stroke:none}
h1{font-size:26px;line-height:1.4;font-weight:700}
.filename{white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere;word-break:break-word}
.solo h1{font-size:21px}
.size,.count{font-size:14px;color:#60718b;font-variant-numeric:tabular-nums}
.solo .size{margin-top:9px}
.dot{display:inline-block;vertical-align:middle;width:3px;height:3px;background:#8798b2;border-radius:50%;margin:0 9px 3px}
a{text-decoration:none;justify-content:center;gap:6px;flex:none;min-height:44px;color:#245CDF;background:#edf3ff;
 border-radius:13px;padding:9px 14px;font-weight:600;font-size:14px;touch-action:manipulation;-webkit-tap-highlight-color:transparent}
a:active{background:#dbe8ff}
a:focus-visible{outline:3px solid #759dff;outline-offset:3px}
.solo a{margin-top:32px;min-height:56px;gap:10px;background:#245CDF;color:white;border-radius:16px;font-size:17px;box-shadow:0 6px 12px rgba(36,92,223,.16)}
.solo a:active{background:#1749c1}
.multiple h1{margin-left:3px}
.count{margin:5px 3px 20px}
ul{list-style:none;padding:1px 18px}
li{gap:13px;padding:19px 0}
li+li{border-top:1px solid #edf1f8}
.tile{justify-content:center;width:44px;height:49px;border-radius:13px;color:#245CDF;background:#f0f5ff;flex:none}
.tile svg{width:25px;height:25px}
.info{flex:1;min-width:0}
h2{font-size:16px;line-height:1.45;font-weight:600}
li .size{font-size:13px;margin-top:4px}
li a svg{width:17px;height:17px}
footer{justify-content:center;gap:7px;font-size:13px;color:#63738c;margin-top:22px}
footer svg{width:16px;height:16px}
.solo+footer{margin-bottom:auto;padding-bottom:22px}
@media(max-width:370px){.shell{padding-left:14px;padding-right:14px}.solo{padding:30px 18px 20px}
 ul{padding:1px 12px}li{gap:9px}li a{padding:9px 10px}.tile{width:37px;height:42px}}
@media(max-width:300px){.tile{display:none}li a svg{display:none}}
@media(max-height:570px){header{margin-bottom:18px}.art{width:94px;margin-bottom:10px}.solo{padding-top:18px}.solo a{margin-top:17px}.solo+footer{padding-bottom:0}}
</style></head><body><div class='shell'>
<header><div class='brand'>
<svg aria-hidden='true' viewBox='0 0 36 36'><rect width='36' height='36' rx='11' fill='#245CDF'/>
<path d='M8 17 28 8 21 28 16.5 20Z' fill='white' stroke='white' stroke-width='1.4'/>
<path d='M16 20 23 13.5' stroke='#245CDF' stroke-width='1.9'/></svg>轻传</div>
<div class='network'><svg aria-hidden='true' viewBox='0 0 24 24'>
<path d='M2 8a15 15 0 0 1 20 0M5.5 12a10 10 0 0 1 13 0M9 16a5 5 0 0 1 6 0'/>
<circle cx='12' cy='19.5' r='.9' fill='currentColor'/></svg>局域网传输</div></header>";

        private const string Foot = @"</main><footer>
<svg aria-hidden='true' viewBox='0 0 24 24'><rect x='2' y='4' width='20' height='13' rx='2'/>
<path d='M12 17v4m-5 0h10'/></svg>下载完成前，请保持电脑端轻传开启</footer>
</div></body></html>";
    }
}
