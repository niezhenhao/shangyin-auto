/**
 * 上音 App 4.3.0 · 内置示例音源
 *
 * @name 内置示例音源
 * @version 1.0.0
 * @author ShangYin
 * @description 演示洛雪音乐（lx-music）自定义源 .js 规范的写法：注册 musicUrl 处理器，
 *              由脚本自行请求接口并解析出可播放地址。可作为自行编写音源的模板。
 *
 * 规范要点：
 * 1) 用 lx.send(lx.EVENT_NAMES.inited, { status, sources }) 声明本脚本支持的音源(source)与能力；
 * 2) 用 lx.on(lx.EVENT_NAMES.request, handler) 注册请求处理器；
 * 3) handler 收到 { source, action, info }，action 为 musicUrl 时返回 Promise<string>。
 */

var scriptInfo = {
  name: '内置示例音源',
  version: '1.0.0',
  author: 'ShangYin',
  description: '演示 lx-music 自定义源规范的示例音源'
}

var SOURCE_ID = 'demo'

var sourcesMap = {}
sourcesMap[SOURCE_ID] = {
  name: scriptInfo.name,
  type: 'music',
  actions: [
    {
      action: 'musicUrl',
      qualitys: ['128k', '320k']
    }
  ]
}

lx.send(lx.EVENT_NAMES.inited, {
  status: true,
  openDevTools: false,
  sources: sourcesMap
})

lx.on(lx.EVENT_NAMES.request, function (params) {
  var source = params.source
  var action = params.action
  var info = params.info || {}
  if (source !== SOURCE_ID) return Promise.reject(new Error('未知音源：' + source))
  if (action !== 'musicUrl') return Promise.reject(new Error('不支持的 action：' + action))
  return getMusicUrl(info.musicInfo, info.type || info.quality || '320k')
})

/**
 * 取播放地址：
 * - 歌曲本身已带直链（例如内置在线试听源返回的 previewUrl）直接返回；
 * - 否则按歌曲标识去公开接口查询一次，解析出可播放地址；
 * - 拿不到地址时 reject，界面会展示这里的错误信息。
 */
function getMusicUrl(musicInfo, quality) {
  return new Promise(function (resolve, reject) {
    try {
      if (!musicInfo) {
        reject(new Error('歌曲信息为空'))
        return
      }
      if (musicInfo.playUrl) {
        resolve(musicInfo.playUrl)
        return
      }
      var trackId = musicInfo.trackId || musicInfo.songId || musicInfo.id || musicInfo.songmid
      if (!trackId) {
        reject(new Error('歌曲缺少可用于解析的标识'))
        return
      }
      var res = lx.request(
        'https://itunes.apple.com/lookup?id=' + encodeURIComponent(trackId) + '&country=cn&limit=1'
      )
      if (!res || res.statusCode !== 200) {
        reject(new Error('接口返回异常：' + (res ? res.statusCode : '无响应')))
        return
      }
      var data = res.body
      if (typeof data === 'string') data = JSON.parse(data)
      var track = data && data.results && data.results[0]
      if (!track || !track.previewUrl) {
        reject(new Error('接口未返回可播放地址'))
        return
      }
      resolve(track.previewUrl)
    } catch (err) {
      reject(err)
    }
  })
}
