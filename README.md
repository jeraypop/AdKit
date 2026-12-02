# AdKit

穿山甲 / 优量汇 广告接入封装库（开屏、Banner、插屏、全屏、激励视频、模板信息流），通过 JitPack 分发。

## 广告开关（adswitch）

开关 JSON 放在 GitHub 仓库 `miaoqidong/miaoqidong.github.io` 的 `adkit` 目录下，按文件名区分 App，
用 `AdConfig.githubSwitchUrls("xxzladswitch.json")` 生成直链列表。请求是并行的，谁先解析成功用谁。

| 地址 | 说明 |
| --- | --- |
| `https://fastly.jsdelivr.net/gh/miaoqidong/miaoqidong.github.io@main/adkit/xxzladswitch.json` | jsDelivr（Fastly），国内可用，约 250~350ms |
| `https://gcore.jsdelivr.net/gh/miaoqidong/miaoqidong.github.io@main/adkit/xxzladswitch.json` | jsDelivr（Gcore），备用 |
| `https://raw.githubusercontent.com/miaoqidong/miaoqidong.github.io/main/adkit/xxzladswitch.json` | 实时无缓存，但国内基本被重置 |
| `https://520821.cn/adkit/xxzladswitch.json` | 自建镜像站 |

## 缓存与刷新

jsDelivr 的响应头是 `Cache-Control: public, max-age=604800, s-maxage=43200`，
即边缘缓存 **12 小时**、客户端 7 天：改完 GitHub 上的 JSON，客户端最长要等 12 小时才拿到新内容。
`raw` 没有 CDN 缓存，改了立即生效（前提是网络能连上）。

需要立刻生效时，先请求一次 purge 地址（GET 即可，返回 JSON 报告）：

```
https://purge.jsdelivr.net/gh/miaoqidong/miaoqidong.github.io@main/adkit/xxzladswitch.json
```

返回示例，`providers` 里为 true 表示对应 CDN 已清理：

```json
{
  "id": "o02OElWyHM6atiqg",
  "status": "finished",
  "paths": {
    "/gh/miaoqidong/miaoqidong.github.io@main/adkit/xxzladswitch.json": {
      "throttled": false,
      "providers": { "CF": true, "FY": true }
    }
  }
}
```

其它开关文件把路径换掉即可，格式为：

```
https://purge.jsdelivr.net/gh/<user>/<repo>@<branch>/<path>
```
