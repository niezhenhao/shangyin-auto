/**
 * @name lx 内置脚本
 * @version 1.3.2
 * @author 上音
 * @description 纯 lx 协议音源：kw 走 lerd 聚合接口(303 二段式)、wy 走 bileizhen 直出接口、tx 走 xunhuisi 解析接口；仅声明 musicUrl，搜索由脚本自身通过各平台只读检索端点提供
 */
'use strict';

var VERSION = '1.3.2';
var LERD = 'https://api.music.lerd.dpdns.org';
var NETEASE_API = 'https://api.bileizhen.top/api/netease';
var QQ_API = 'https://api.xunhuisi.store/API/QQMusic/Song.php';

var KW_SEARCH = 'https://search.kuwo.cn/r.s?client=kt&all={kw}&pn=0&rn=30&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1';
var WY_SEARCH = 'https://music.163.com/api/search/get/web?s={kw}&type=1&limit=30';
var TX_SEARCH = 'https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=30&w={kw}&format=json&cr=1&new_json=1&aggr=1&lossless=0&catZhida=1&platform=yqq.json';

var KW_BR = { '128k': '128k', '192k': '192k', '320k': '320k', 'flac': 'flac', 'flac24bit': 'flac24bit' };

var SOURCE_META = {
  kw: { name: '酷我·内置', type: 'music', actions: ['musicUrl'], qualitys: ['320k', '128k'] },
  wy: { name: '网易云·内置', type: 'music', actions: ['musicUrl'], qualitys: ['320k', '128k'] },
  tx: { name: 'QQ音乐·内置', type: 'music', actions: ['musicUrl'], qualitys: ['320k', '128k'] }
};

function enc(v) {
  return encodeURIComponent(String(v === undefined || v === null ? '' : v));
}

function clean(v) {
  return String(v === undefined || v === null ? '' : v)
    .replace(/&nbsp;/g, ' ')
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/<[^>]+>/g, '')
    .trim();
}

/**
 * v1.2.0：兼容两种宿主调用形态
 *   1) 官方 lx 协议：info = { type: '320k', musicInfo: { name, songmid, rid, ... } }
 *   2) 扁平形态：   info = { type: '320k', name, singer, songmid, ... }
 * 统一合并为平面对象（musicInfo 优先，顶层非空字段补齐），避免取流时读不到歌名/歌曲 ID。
 */
function pickMusicInfo(info) {
  var src = info || {};
  var mi = (src.musicInfo && typeof src.musicInfo === 'object') ? src.musicInfo : {};
  var out = {};
  var k;
  for (k in mi) {
    if (Object.prototype.hasOwnProperty.call(mi, k)) out[k] = mi[k];
  }
  for (k in src) {
    if (k === 'musicInfo' || k === 'type') continue;
    if (!Object.prototype.hasOwnProperty.call(src, k)) continue;
    if (out[k] === undefined || out[k] === null || out[k] === '') out[k] = src[k];
  }
  return out;
}

function safeParse(text) {
  if (text && typeof text === 'object') return text;
  var s = String(text === undefined || text === null ? '' : text).replace(/^\uFEFF/, '').trim();
  if (!s) throw new Error('响应为空');
  try {
    return JSON.parse(s);
  } catch (e) {
    var i = s.indexOf('{');
    var j = s.lastIndexOf('}');
    if (i >= 0 && j > i) {
      try { return JSON.parse(s.slice(i, j + 1)); } catch (e2) {}
    }
    throw new Error('响应不是 JSON：' + s.slice(0, 60));
  }
}

function httpGet(url, headers, timeout) {
  return new Promise(function (resolve, reject) {
    lx.request(url, {
      method: 'GET',
      headers: headers || {},
      timeout: timeout || 15000
    }, function (err, resp) {
      if (err) { reject(new Error(String(err.message || err))); return; }
      var code = resp && resp.statusCode ? resp.statusCode : 0;
      if (code < 200 || code > 299) { reject(new Error('HTTP ' + code)); return; }
      resolve(resp);
    });
  });
}

function httpPostJson(url, obj, headers, timeout) {
  var hd = { 'Content-Type': 'application/json' };
  for (var k in (headers || {})) { if (Object.prototype.hasOwnProperty.call(headers, k)) hd[k] = headers[k]; }
  return new Promise(function (resolve, reject) {
    lx.request(url, {
      method: 'POST',
      headers: hd,
      body: JSON.stringify(obj || {}),
      timeout: timeout || 20000
    }, function (err, resp) {
      if (err) { reject(new Error(String(err.message || err))); return; }
      var code = resp && resp.statusCode ? resp.statusCode : 0;
      if (code < 200 || code > 299) { reject(new Error('HTTP ' + code)); return; }
      resolve(resp);
    });
  });
}

function dig(obj, path) {
  if (!path || !path.length) return undefined;
  var cur = obj;
  for (var i = 0; i < path.length; i++) {
    var key = path[i];
    if (i === 0 && key === 'body') continue;
    if (cur === null || cur === undefined) return undefined;
    cur = cur[key];
  }
  return cur;
}

function textOf(resp) {
  if (!resp) return '';
  if (typeof resp.body === 'string') return resp.body;
  if (resp.body && typeof resp.body === 'object') return JSON.stringify(resp.body);
  return String(resp.raw || '');
}

// ---------------------------------------------------------------- 搜索

function searchKw(keyword) {
  var url = KW_SEARCH.replace('{kw}', enc(keyword));
  return httpGet(url, { 'Referer': 'http://www.kuwo.cn/', 'User-Agent': 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36' })
    .then(function (resp) {
      var j = safeParse(textOf(resp));
      var arr = j.abslist || (j.data && j.data.abslist) || [];
      var list = [];
      for (var i = 0; i < arr.length; i++) {
        var it = arr[i] || {};
        var name = clean(it.SONGNAME || it.name);
        var rid = String(it.MUSICRID || it.rid || it.MUSICRID_ || '').replace(/^MUSIC_/, '');
        if (!name || !rid) continue;
        list.push({
          name: name,
          singer: clean(it.ARTIST || it.artist),
          songmid: rid,
          id: rid,
          rid: rid,
          albumName: clean(it.ALBUM || it.album),
          album_id: String(it.ALBUMID || ''),
          duration: String(it.DURATION || ''),
          img: ''
        });
      }
      if (!list.length) throw new Error('酷我搜索返回 0 条');
      return list;
    });
}

function searchWy(keyword) {
  var url = WY_SEARCH.replace('{kw}', enc(keyword));
  return httpGet(url, { 'Referer': 'https://music.163.com/', 'User-Agent': 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36' })
    .then(function (resp) {
      var j = safeParse(textOf(resp));
      var songs = (j.result && j.result.songs) || [];
      var list = [];
      for (var i = 0; i < songs.length; i++) {
        var it = songs[i] || {};
        if (!it.name || !it.id) continue;
        var artists = it.artists || it.ar || [];
        var names = [];
        for (var k = 0; k < artists.length; k++) { names.push(artists[k].name || ''); }
        var album = it.album || it.al || {};
        list.push({
          name: clean(it.name),
          singer: clean(names.join('/')),
          songmid: String(it.id),
          id: String(it.id),
          albumName: clean(album.name || ''),
          album_id: String(album.id || ''),
          duration: String(Math.round((it.duration || 0) / 1000)),
          img: String(album.picUrl || '')
        });
      }
      if (!list.length) throw new Error('网易云搜索返回 0 条');
      return list;
    });
}

function searchTx(keyword) {
  var url = TX_SEARCH.replace('{kw}', enc(keyword));
  return httpGet(url, { 'Referer': 'https://y.qq.com/', 'User-Agent': 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36' })
    .then(function (resp) {
      var j = safeParse(textOf(resp));
      var data = j.data || {};
      var song = data.song || {};
      var arr = song.list || [];
      var list = [];
      for (var i = 0; i < arr.length; i++) {
        var it = arr[i] || {};
        var mid = it.mid || it.songmid || '';
        if (!it.title && !it.name) continue;
        if (!mid) continue;
        var singers = it.singer || [];
        var names = [];
        for (var k = 0; k < singers.length; k++) { names.push(singers[k].name || ''); }
        var album = it.album || {};
        list.push({
          name: clean(it.title || it.name),
          singer: clean(names.join('/')),
          songmid: String(mid),
          id: String(mid),
          albumName: clean(album.name || ''),
          album_id: String(album.id || ''),
          duration: String(it.interval || ''),
          img: album.mid ? ('https://y.gtimg.cn/music/photo_new/T002R300x300M000' + album.mid + '.jpg') : ''
        });
      }
      if (!list.length) throw new Error('QQ音乐搜索返回 0 条');
      return list;
    });
}

// ---------------------------------------------------------------- 取流

function resolveKw(info, quality) {
  var rid = String(info.rid || info.songmid || info.songId || '').replace(/^MUSIC_/, '').trim();
  if (!rid) return Promise.reject(new Error('缺少酷我歌曲 rid'));
  var br = KW_BR[quality] || '320k';
  var payload = {
    source: 'kw',
    type: br,
    musicInfo: { source: 'kw', songmid: rid, rid: rid, name: info.name || '', singer: info.singer || '' }
  };
  return httpPostJson(LERD + '/kw', payload).then(function (resp) {
    var j = safeParse(textOf(resp));
    if (j.code === 200) {
      var u0 = (j.data && (j.data.url || j.data)) || '';
      if (typeof u0 === 'string' && u0.indexOf('http') === 0) return u0;
      throw new Error('接口 code=200 但没给出直链');
    }
    if (j.code === 303) {
      var data = j.data || {};
      var req = data.request || {};
      var rule = data.response || {};
      if (!req.url) throw new Error('303 响应缺少二次请求地址');
      var opts = req.options || {};
      var method = String(opts.method || 'GET').toUpperCase();
      var hd = opts.headers || {};
      var step = method === 'POST' ? httpPostJson(req.url, opts.body || {}, hd) : httpGet(req.url, hd, 20000);
      return step.then(function (resp2) {
        var up = safeParse(textOf(resp2));
        var ck = rule.check;
        if (ck && ck.key) {
          var got = dig(up, ck.key);
          if (String(got) !== String(ck.value)) {
            throw new Error('上游校验失败(' + ck.key.join('.') + '=' + got + '，期望 ' + ck.value + ')');
          }
        }
        var url = dig(up, rule.url || ['data', 'url']);
        if (!url || String(url).indexOf('http') !== 0) throw new Error('上游没有返回可用直链');
        return String(url).replace(/\\\//g, '/');
      });
    }
    throw new Error('lerd 接口 code=' + j.code + (j.msg ? ' ' + j.msg : ''));
  });
}

function resolveWy(info, quality) {
  var id = String(info.songmid || info.songId || info.id || '').replace(/[^0-9]/g, '');
  if (!id) return Promise.reject(new Error('缺少网易云歌曲 id'));
  return Promise.resolve(NETEASE_API + '?id=' + id);
}

function resolveTx(info, quality) {
  var name = clean(info.name || '');
  if (!name) return Promise.reject(new Error('缺少QQ音乐歌曲名'));
  var url = QQ_API + '?name=' + enc(name) + '&n=1';
  return httpGet(url, { 'User-Agent': 'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36' }, 20000)
    .then(function (resp) {
      var j = safeParse(textOf(resp));
      var code = j.code === undefined ? 200 : j.code;
      if (String(code) !== '200') throw new Error('解析接口 code=' + code + (j.msg ? ' ' + j.msg : ''));
      var u = j.music_url || j.url || (j.data && (j.data.url || j.data.music_url)) || '';
      if (!u || String(u).indexOf('http') !== 0) throw new Error('解析接口没有返回 music_url');
      return String(u);
    });
}

// ---------------------------------------------------------------- 事件

lx.on(lx.EVENT_NAMES.request, function (req) {
  var source = String((req && req.source) || '');
  var action = String((req && req.action) || '');
  var info = (req && req.info) || {};

  if (action === 'search') {
    var keyword = clean(info.keyword || '');
    if (!keyword) return Promise.reject(new Error('缺少搜索关键词'));
    var task;
    if (source === 'kw') task = searchKw(keyword);
    else if (source === 'wy') task = searchWy(keyword);
    else if (source === 'tx') task = searchTx(keyword);
    else return Promise.reject(new Error('未知音源：' + source));
    return task.then(function (list) { return { list: list }; });
  }

  if (action === 'musicUrl') {
    var mi = pickMusicInfo(info);
    var quality = String(info.type || mi.type || mi.quality || '320k');
    var job;
    if (source === 'kw') job = resolveKw(mi, quality);
    else if (source === 'wy') job = resolveWy(mi, quality);
    else if (source === 'tx') job = resolveTx(mi, quality);
    else return Promise.reject(new Error('未知音源：' + source));
    return job.then(function (url) {
      return { url: url, source: source, quality: quality };
    });
  }

  return Promise.reject(new Error('不支持的动作：' + action));
});

lx.send(lx.EVENT_NAMES.inited, {
  status: true,
  openDevTools: false,
  name: 'lx 内置脚本',
  version: VERSION,
  sources: SOURCE_META
});

if (typeof console !== 'undefined' && console.log) {
  console.log('[builtin-lx-source] v' + VERSION + ' ready, sources=' + Object.keys(SOURCE_META).join(','));
}
