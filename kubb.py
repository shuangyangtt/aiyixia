"""爱壹夏 · 片源信息：调用爱壹帆网页自己用的公开列表 / 搜索接口，整理成统一格式。
（详情、剧集和播放地址需要网页签名，由内嵌的隐藏浏览器获取，见 aiyixia.py 的 Fetcher。）"""
import json
import re
import urllib.parse
import urllib.request

UA = ("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/605.1.15 "
      "(KHTML, like Gecko) Version/18.0 Safari/605.1.15")

CATEGORIES = [            # (名称, cid)
    ("全部", "0,1"),
    ("电影", "0,1,3"),
    ("电视剧", "0,1,4"),
    ("综艺", "0,1,5"),
    ("动漫", "0,1,6"),
]
SORTS = [("最新", 0), ("最热", 2), ("评分最高", 3)]
PAGE_SIZE = 36


def _get_json(url, timeout=20):
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Referer": "https://www.kubb.tv/"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _info(j):
    d = (j or {}).get("data") or {}
    if d.get("code") not in (0, None):
        raise RuntimeError(d.get("msg") or "接口返回错误")
    info = d.get("info") or []
    return info[0] if info else {}


def cover_url(img, w=216, h=309):
    """封面原图多是 gif，让图床转成指定大小的 jpg。"""
    if not img:
        return ""
    img = img.split("?")[0]
    return f"{img}?w={w}&h={h}&format=jpg&mode=stretch"


def _year(v):
    m = re.search(r"(19|20)\d\d", str(v or ""))
    return m.group(0) if m else ""


def _score(v):
    v = str(v or "").strip()
    return "" if not v or v in ("暂无评分", "0", "0.0") else v


def norm_list_item(r):
    """分类列表（/api/list/Search）里的一条。"""
    return dict(
        key=r.get("key") or "",
        title=r.get("title") or "",
        cover=r.get("image") or "",
        kind=r.get("atypeName") or "",
        genre=(r.get("cidMapper") or r.get("cid") or "").replace(",", " "),
        region=r.get("regional") or "",
        year=_year(r.get("year")),
        lang=r.get("lang") or "",
        score=_score(r.get("score")),
        status=r.get("lastName") or "",
        serial=bool(r.get("isSerial")) or not r.get("isFilm", True),
        stars=r.get("starring") or "",
        director=r.get("directed") or "",
        desc=r.get("contxt") or "",
    )


def norm_search_item(r):
    """搜索（/v3/list/briefsearch）里的一条：这个接口的字段名对不上，影片 key 放在 contxt 里。"""
    eps = ((r.get("languagesPlayList") or {}).get("playList")) or []
    key = r.get("contxt") or ""
    if not re.fullmatch(r"[A-Za-z0-9_-]{6,16}", key):
        key = ""
    return dict(
        key=key,
        title=r.get("title") or "",
        cover=r.get("imgPath") or "",
        kind=r.get("atypeName") or "",
        genre=r.get("cid") or "",
        region=r.get("regional") or "",
        year=_year(r.get("postTime")),
        lang=r.get("lang") or "",
        score=_score(r.get("score")),
        status=r.get("lastName") or "",
        serial=len(eps) > 1 or "集" in (r.get("lastName") or ""),
        stars=r.get("starring") or "",
        director=r.get("directed") or "",
        desc=r.get("shortDes") or "",
    )


def browse(cid="0,1", orderby=0, page=1, size=PAGE_SIZE):
    q = dict(cinema=1, page=page, size=size, orderby=orderby, desc=1, cid=cid,
             isserial=-1, isIndex=-1, isfree=-1, isVertical=-1)
    info = _info(_get_json("https://m10.kubb.tv/api/list/Search?" + urllib.parse.urlencode(q)))
    items = [norm_list_item(r) for r in info.get("result") or []]
    return [i for i in items if i["key"]], int(info.get("recordcount") or 0)


def search(keyword, page=1, size=PAGE_SIZE):
    q = dict(tags=keyword, orderby=4, page=page, size=size, desc=1, isserial=-1, v=1)
    info = _info(_get_json("https://rankv21.kubb.tv/v3/list/briefsearch?" + urllib.parse.urlencode(q)))
    items = [norm_search_item(r) for r in info.get("result") or []]
    return [i for i in items if i["key"]], int(info.get("recordcount") or 0)


def hot_keywords(size=12):
    try:
        j = _get_json(f"https://rankv21.kubb.tv/v3/list/gethotsearchlist?cinema=1&size={size}&cacheable=1")
        d = (j.get("data") or {}).get("info") or []
        if d and isinstance(d[0], list):      # 这个接口多包了一层
            d = d[0]
        out = []
        for r in d:
            t = r.get("title") or r.get("keyword") or r.get("name") if isinstance(r, dict) else None
            if t:
                out.append(t)
        return out[:size]
    except Exception:  # noqa: BLE001
        return []


def norm_detail(det, playlist):
    """隐藏浏览器拿到的详情 + 剧集列表。"""
    det = det or {}
    eps = [dict(key=p.get("key"), name=str(p.get("name") or "").strip()) for p in (playlist or []) if p.get("key")]
    return dict(
        key=det.get("key") or "",
        title=det.get("title") or "",
        cover=det.get("imgPath") or "",
        kind=det.get("channel") or "",
        genre=(det.get("cidMapper") or det.get("videoType") or "").replace(",", " "),
        region=det.get("regional") or "",
        year=_year(det.get("post_Year")),
        lang=det.get("language") or "",
        score=_score(det.get("score")),
        status=det.get("lastName") or "",
        update=det.get("updateweekly") or "",
        stars="、".join(det.get("stars") or []),
        director="、".join(det.get("directors") or []),
        desc=(det.get("contxt") or "").strip(),
        views=det.get("view") or 0,
        episodes=eps,
        serial=len(eps) > 1,
    )


if __name__ == "__main__":
    import sys
    if len(sys.argv) > 1:
        items, n = search(sys.argv[1])
    else:
        items, n = browse()
    print(n)
    for i in items[:5]:
        print(i["key"], i["title"], i["kind"], i["year"], i["region"], i["score"], i["status"])
