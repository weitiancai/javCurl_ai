# -*- coding: utf-8 -*-
"""
JavDB 采集端（AI 优化版） - 佳片有约
=====================================================================
与 javCrul.py（原始版）的区别：
  1. 去重改为【批量 HTTP 接口】：POST /api/crawler/check/batch，一次请求判断一批标题，
     不再逐条 GET /api/exists；也不再直连 MySQL。
  2. 采集记录通过 POST /api/crawler/need-view/batch-save 写入服务器（标题 + 磁力 + 来源页）。
  3. 本地按“归一化番号”做运行内去重（规则与服务端 CodeNormalizer 保持一致）。
  4. 服务端未升级时自动降级为旧的 /api/exists 逐条判断（并提示），保证随时可跑。
  5. 默认前 30 页 / 10 并发（可配置）、评分 > 4.5 且评价人数 > 600 过滤，
     只输出并保存成功提取到 magnet 的条目、结果文件按结束时间命名。
  6. 内置全局限速器：控制每秒请求数、429 全局冷却与自适应降速，避免被站点限流。

用法：
  python3 javCrul_ai.py                                   # 默认 30 页 / 10 并发 / 4 rps
  python3 javCrul_ai.py --pages 5 --concurrency 3
  python3 javCrul_ai.py --rps 2 --delay 0.5               # 更慢：每秒 2 个请求 + 每次再等 0.5s
  python3 javCrul_ai.py --rps 0                           # 关闭限速（不推荐）
  python3 javCrul_ai.py --pages 1 --min-count 0 --min-score 0 --dry-run
  python3 javCrul_ai.py --api-base http://127.0.0.1:8083   # 在服务器本机调试时直连新服务
"""

import argparse
import asyncio
import json
import os
import random
import re
import sys
import time
from datetime import datetime

import aiohttp
from bs4 import BeautifulSoup

# ==================== 配置 ====================

DEFAULT_PAGES = 30                      # 抓取页数（前 N 页）
DEFAULT_CONCURRENCY = 10                # 并发数
DEFAULT_MIN_SCORE = 4.5                 # 最低评分（严格大于）
DEFAULT_MIN_COUNT = 600                 # 最低评价人数（严格大于）
DEFAULT_RPS = 4.0                       # 全局限速：每秒最多请求数（0 = 不限速）
DEFAULT_MIN_INTERVAL = 0.0              # 两次请求最小间隔（秒，0 = 由 --rps 换算）
DEFAULT_DELAY = 0.0                     # 每次请求前额外等待（秒）
DEFAULT_COOLDOWN = 20.0                 # 遇到 429 时全局暂停（秒）
DEFAULT_PROXY = os.environ.get("JAVCRUL_PROXY", "")
DEFAULT_OUTPUT_DIR = "output"           # 结果目录，文件名 magnet_YYYYmmdd_HHMMSS.txt
# 默认走 nginx 9099（服务器安全组只放行了 9099/8081，8083 仅本机可访问）
DEFAULT_API_BASE = os.environ.get("JAVCRUL_API_BASE", "http://YOUR_SERVER:9099")
DEFAULT_BATCH_SIZE = 100                # 每次批量判断的标题数
DEFAULT_API_KEY = os.environ.get("JAVCRUL_API_KEY", "")

BASE_URL = "https://javdb.com/?page="
DETAIL_URL = "https://javdb.com"

USER_AGENT = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
)
HEADERS = {"User-Agent": USER_AGENT}

REQUEST_TIMEOUT = 25                    # 单次网页请求超时（秒）
API_TIMEOUT = 60                        # 单次接口请求超时（秒）
MAX_RETRIES = 5                         # 请求重试次数（含 429 退避）


# ==================== 日志 ====================

def log(msg, level="INFO"):
    ts = datetime.now().strftime("%H:%M:%S.%f")[:-3]
    icons = {"INFO": "ℹ️", "WARN": "⚠️", "ERROR": "❌", "SUCCESS": "✅"}
    print(f"[{ts}] {icons.get(level, 'ℹ️')} [{level}] {msg}", flush=True)


# ==================== 番号归一化（与服务端 CodeNormalizer 保持一致） ====================

_EXTS = (
    ".mp4", ".mkv", ".avi", ".wmv", ".mov", ".rmvb", ".ts", ".m4v", ".flv",
    ".iso", ".torrent", ".mpg", ".mpeg", ".webm", ".bik", ".zip", ".rar", ".7z",
)
_FC2 = re.compile(r"fc2[\s_-]*ppv[\s_-]*(\d{3,10})")
_DATE_CODE = re.compile(r"(?<!\d)(\d{6})[-_](\d{3})(?!\d)")
_STD = re.compile(r"(\d{0,4})(?<![a-z])([a-z]{2,10})[\s_-]?(\d{2,6})(?!\d)")


def _extract(s):
    last = None
    for m in _FC2.finditer(s):
        last = "fc2ppv" + m.group(1)
    if last:
        return last
    for m in _DATE_CODE.finditer(s):
        last = m.group(1) + m.group(2)
    if last:
        return last
    for m in _STD.finditer(s):
        last = m.group(1) + m.group(2) + m.group(3)
    return last or ""


def normalize_code(raw):
    """归一化番号：去扩展名 → 小写 → 去掉 @ 之前的站点前缀 → 提取番号（紧缩 + 小写）"""
    if not raw:
        return ""
    s = raw.strip().lower()
    if not s:
        return ""
    for ext in _EXTS:
        if s.endswith(ext) and len(s) > len(ext):
            s = s[: -len(ext)]
            break
    at = s.rfind("@")
    if at >= 0 and at < len(s) - 1:
        tail = _extract(s[at + 1:])
        if tail:
            return tail
    return _extract(s)


# ==================== 网页解析 ====================

def parse_score(score_text):
    """从 '4.33分, 由32人評價' 解析出 (评分, 评价人数)"""
    score = count = None
    m = re.search(r"([\d.]+)\s*分", score_text)
    if m:
        try:
            score = float(m.group(1))
        except ValueError:
            pass
    m = re.search(r"由\s*([\d,]+)\s*人", score_text)
    if m:
        try:
            count = int(m.group(1).replace(",", ""))
        except ValueError:
            pass
    return score, count


def parse_list_page(html, min_score, min_count):
    """解析列表页，返回符合分数条件的条目 [(title, detail_url)]"""
    if not html:
        return []
    if "由於版權限制" in html or "版权限制" in html or "copyright restrictions" in html.lower():
        log("网站访问被版权限制阻止，请检查网络/代理", "WARN")
        return []

    soup = BeautifulSoup(html, "html.parser")
    items = soup.find_all("div", class_="item")
    if not items:
        items = soup.find_all("div", class_="video-item")

    results = []
    for item in items:
        try:
            title_div = item.find("div", class_="video-title")
            if not title_div or not title_div.find("strong"):
                continue
            title = title_div.find("strong").get_text(strip=True)
            if not title:
                continue

            score_el = item.find("span", class_="value")
            if not score_el:
                continue
            score, count = parse_score(score_el.get_text(" ", strip=True))
            if score is None or count is None:
                continue
            if not (score > min_score and count > min_count):
                continue

            detail_url = None
            box = item.find("a", class_="box") or item.find("a", href=re.compile(r"^/v/"))
            if box and box.get("href"):
                detail_url = DETAIL_URL + box["href"]
            else:
                cover = item.find("div", class_="cover")
                if cover and cover.find("img"):
                    src = cover.find("img").get("src") or ""
                    vid = src.split("/")[-1].split(".")[0]
                    if vid and vid != "无地址":
                        detail_url = DETAIL_URL + "/v/" + vid
            if not detail_url:
                continue

            results.append((title, detail_url))
        except Exception:
            continue
    return results


def extract_magnet_from_html(html):
    """从详情页 HTML 提取 magnet，提取不到返回 None"""
    if not html:
        return None
    soup = BeautifulSoup(html, "html.parser")

    links = soup.find_all("a", href=re.compile(r"^magnet:"))
    if links and links[0].get("href"):
        return links[0]["href"].strip()

    elems = soup.find_all(attrs={"data-clipboard-text": re.compile(r"^magnet:")})
    if elems and elems[0].get("data-clipboard-text"):
        return elems[0]["data-clipboard-text"].strip()

    text = soup.get_text(" ")
    matches = re.findall(r"magnet:\?xt=urn:btih:[a-fA-F0-9]{40}[^\s<>\"]*", text)
    if matches:
        return matches[0]
    return None



# ==================== 限速控制 ====================

class RateLimiter:
    """
    全局限速器（所有并发任务共用一个实例）：
      - rps / min_interval：限制全局每秒请求数，避免把站点打限流
      - cooldown：某个请求被 429 后，所有任务一起暂停（避免边退避边继续打）
      - 自适应：被限流后自动拉大请求间隔，成功后逐步恢复
    """

    def __init__(self, rps=0.0, min_interval=0.0, cooldown=20.0, max_interval=10.0):
        base = float(min_interval or 0.0)
        if rps and rps > 0:
            base = max(base, 1.0 / float(rps))
        self.base_interval = base
        self.interval = base
        self.max_interval = max(float(max_interval), base)
        self.cooldown = float(cooldown)
        self._next_time = 0.0
        self._lock = asyncio.Lock()
        self.rate_limited = 0   # 累计 429 次数

    async def acquire(self):
        """排队领取一个请求名额（按全局间隔错峰）"""
        async with self._lock:
            now = time.monotonic()
            wait = max(self._next_time - now, 0.0)
            self._next_time = max(now, self._next_time) + self.interval
        if wait > 0:
            await asyncio.sleep(wait)

    def on_success(self):
        if self.interval > self.base_interval:
            self.interval = max(self.base_interval, self.interval * 0.9)

    def on_rate_limited(self, retry_after=None):
        self.rate_limited += 1
        pause = float(retry_after) if retry_after else self.cooldown
        self._next_time = max(self._next_time, time.monotonic() + pause)
        self.interval = min(max(self.interval * 1.5, self.base_interval), self.max_interval)

# ==================== 网络请求 ====================

async def fetch_html(session, url, semaphore, tag="", proxy=None,
                     limiter=None, delay=0.0, max_retries=MAX_RETRIES):
    """带重试、429 退避、全局限速与并发控制的网页抓取"""
    for attempt in range(1, max_retries + 1):
        try:
            if limiter is not None:
                await limiter.acquire()          # 全局限速：按间隔错峰发请求
            if delay > 0:
                await asyncio.sleep(delay)       # 额外放慢
            else:
                await asyncio.sleep(random.uniform(0.05, 0.25))  # 抖动，分散峰值
            async with semaphore:
                async with session.get(
                    url,
                    headers=HEADERS,
                    timeout=aiohttp.ClientTimeout(total=REQUEST_TIMEOUT),
                    proxy=proxy,
                ) as resp:
                    if resp.status == 200:
                        if limiter is not None:
                            limiter.on_success()
                        return await resp.text(errors="ignore")
                    if resp.status == 429:
                        retry_after = resp.headers.get("Retry-After")
                        wait = float(retry_after) if (retry_after or "").isdigit() else min(2 ** attempt, 30)
                        if limiter is not None:
                            limiter.on_rate_limited(wait)   # 全局冷却 + 自适应降速
                        if attempt < max_retries:
                            log(f"{tag} 被限流(429)，全局暂停 {wait:.0f}s 后重试: {url}", "WARN")
                            await asyncio.sleep(wait)
                            continue
                        log(f"{tag} 被限流(429)，已达最大重试: {url}", "WARN")
                        return ""
                    log(f"{tag} HTTP {resp.status}: {url} (第 {attempt} 次)", "WARN")
        except asyncio.TimeoutError:
            log(f"{tag} 请求超时: {url} (第 {attempt} 次)", "WARN")
        except Exception as e:
            log(f"{tag} 请求失败: {url} -> {e} (第 {attempt} 次)", "WARN")
        if attempt < max_retries:
            await asyncio.sleep(1.5 * attempt)
    return ""


API_RETRIES = 3                        # 接口调用重试次数（应对偶发 502/超时）


async def api_post(session, url, payload, api_key, tag=""):
    """调用服务端接口，返回 (状态码, 响应体文本)；失败会自动重试"""
    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["X-API-Key"] = api_key
    status, text = 0, ""
    for attempt in range(1, API_RETRIES + 1):
        try:
            async with session.post(
                url,
                data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers=headers,
                timeout=aiohttp.ClientTimeout(total=API_TIMEOUT),
            ) as resp:
                status, text = resp.status, await resp.text(errors="ignore")
                if status == 200:
                    return status, text
                log(f"{tag} 接口返回 HTTP {status}（第 {attempt}/{API_RETRIES} 次）", "WARN")
        except Exception as e:
            log(f"{tag} 接口调用失败 {url} -> {e}（第 {attempt}/{API_RETRIES} 次）", "WARN")
        if attempt < API_RETRIES:
            await asyncio.sleep(1.5 * attempt)
    return status, text


async def api_get(session, url, params, tag=""):
    """GET 接口，返回 (状态码, 响应体文本)；失败会自动重试"""
    status, text = 0, ""
    for attempt in range(1, API_RETRIES + 1):
        try:
            async with session.get(url, params=params, timeout=aiohttp.ClientTimeout(total=20)) as resp:
                status, text = resp.status, await resp.text(errors="ignore")
                if status == 200:
                    return status, text
                log(f"{tag} 接口返回 HTTP {status}（第 {attempt}/{API_RETRIES} 次）", "WARN")
        except Exception as e:
            log(f"{tag} 接口调用失败 {url} -> {e}（第 {attempt}/{API_RETRIES} 次）", "WARN")
        if attempt < API_RETRIES:
            await asyncio.sleep(1.5 * attempt)
    return status, text


# ==================== 去重 ====================

async def check_titles_batch(session, titles, args, semaphore):
    """
    批量判断标题是否已采集。
    返回 (info_map, legacy_mode)：
      info_map: {title: {"exists": bool, "matchType": str, "matchedTitle": str|None}}
      legacy_mode: True 表示服务端不支持批量接口，已降级为逐条 /api/exists
    """
    info_map = {}
    legacy_mode = False
    url = args.api_base.rstrip("/") + "/api/crawler/check/batch"

    for start in range(0, len(titles), args.batch_size):
        chunk = titles[start:start + args.batch_size]
        status, text = await api_post(session, url, {"titles": chunk}, args.api_key, tag="[批量判断]")
        if status == 200:
            try:
                data = json.loads(text)
                for item in data.get("results", []):
                    info_map[item.get("input")] = {
                        "exists": bool(item.get("exists")),
                        "matchType": item.get("matchType"),
                        "matchedTitle": item.get("matchedTitle"),
                    }
                log(f"批量判断 {len(chunk)} 条：已存在 {data.get('existsCount')} 条，"
                    f"耗时 {data.get('elapsedMs')}ms", "INFO")
                continue
            except Exception as e:
                log(f"批量判断响应解析失败: {e}", "WARN")
        # 任何非 200 都降级为逐条判断；绝不能把“请求失败”当成“未采集”
        log(f"批量判断接口不可用（HTTP {status}），降级为旧版逐条 /api/exists", "WARN")
        legacy_mode = True
        break

    if legacy_mode:
        info_map = await check_titles_legacy(session, titles, args, semaphore)
    ensure_all_checked(titles, info_map)
    return info_map, legacy_mode


def ensure_all_checked(titles, info_map):
    """去重结果必须覆盖全部标题，否则中止（避免把已采集的影片重复输出）"""
    missing = [t for t in titles if t not in info_map]
    if missing:
        raise RuntimeError(
            f"去重结果不完整：{len(missing)}/{len(titles)} 条未判断成功，"
            f"为避免重复采集已中止（示例: {missing[:5]}）"
        )


async def check_titles_legacy(session, titles, args, semaphore):
    """旧版逐条判断（服务端未升级时的兜底）"""
    url = args.api_base.rstrip("/") + "/api/exists"
    info_map = {}
    failures = []

    async def one(title):
        async with semaphore:
            status, text = await api_get(session, url, {"title": title}, tag="[逐条判断]")
            if status != 200:
                failures.append((title, status))
                return
            info_map[title] = {
                "exists": text.strip().lower() == "true",
                "matchType": "LEGACY",
                "matchedTitle": None,
            }

    await asyncio.gather(*(one(t) for t in titles), return_exceptions=True)
    if failures:
        raise RuntimeError(
            f"逐条去重失败 {len(failures)}/{len(titles)} 条（首个 HTTP {failures[0][1]}），"
            f"为避免重复采集已中止"
        )
    log(f"逐条判断完成 {len(info_map)} 条", "INFO")
    return info_map


# ==================== 主流程 ====================

async def crawl(args):
    semaphore = asyncio.Semaphore(args.concurrency)
    proxy = args.proxy or None
    limiter = RateLimiter(rps=args.rps, min_interval=args.min_interval, cooldown=args.cooldown)

    # 结果文件：先写临时文件，结束时按“结束时间(到秒)”重命名
    os.makedirs(args.output_dir, exist_ok=True)
    tmp_path = os.path.join(
        args.output_dir,
        f".magnet_tmp_{os.getpid()}_{datetime.now().strftime('%Y%m%d_%H%M%S')}.txt",
    )
    out_fp = open(tmp_path, "a", encoding="utf-8")
    log(f"临时输出: {os.path.abspath(tmp_path)}（结束时按结束时间重命名）", "INFO")

    connector = aiohttp.TCPConnector(limit=args.concurrency * 2, ssl=False)
    async with aiohttp.ClientSession(connector=connector, trust_env=True) as session:
        # ---------- 阶段 1：并发抓取列表页 ----------
        log(f"开始抓取前 {args.pages} 页，并发数 {args.concurrency}，代理: {proxy or '无'}", "INFO")
        log(f"筛选条件：评分 > {args.min_score} 且 评价人数 > {args.min_count}", "INFO")
        log(f"限速：{args.rps if args.rps > 0 else '不限'} rps（最小间隔 {limiter.base_interval:.2f}s），"
            f"每次额外等待 {args.delay:.2f}s，429 全局冷却 {args.cooldown:.0f}s", "INFO")
        page_urls = [f"{BASE_URL}{i}" for i in range(1, args.pages + 1)]

        async def fetch_list(page_url, idx):
            html = await fetch_html(session, page_url, semaphore, tag=f"[列表 {idx}]", proxy=proxy,
                                    limiter=limiter, delay=args.delay, max_retries=args.max_retries)
            items = parse_list_page(html, args.min_score, args.min_count)
            log(f"[列表 {idx}/{args.pages}] 符合评分条件的条目 {len(items)} 个", "INFO")
            return items

        t0 = time.time()
        page_results = await asyncio.gather(
            *(fetch_list(u, i) for i, u in enumerate(page_urls, 1)),
            return_exceptions=True,
        )

        candidates = []
        seen_keys = set()
        for res in page_results:
            if isinstance(res, Exception):
                continue
            for title, detail_url in res:
                code = normalize_code(title)
                key = code if code else title.strip().lower()  # 无番号时按原标题去重
                if key in seen_keys:
                    continue
                seen_keys.add(key)
                candidates.append((title, detail_url))

        log(f"列表页抓取完成，候选 {len(candidates)} 个（已按番号去重），耗时 {time.time() - t0:.1f}s", "SUCCESS")

        # ---------- 阶段 2：批量去重（服务端只查 menu = 已下载入库） ----------
        t1 = time.time()
        titles = [t for t, _ in candidates]
        try:
            info_map, legacy_mode = await check_titles_batch(session, titles, args, semaphore)
        except Exception as e:
            log(f"去重失败：{e}", "ERROR")
            log("已中止本次运行，未生成结果文件（避免把已采集的影片重复输出）", "ERROR")
            out_fp.close()
            try:
                os.remove(tmp_path)
            except OSError:
                pass
            raise
        todo = [(t, u) for t, u in candidates if not info_map.get(t, {}).get("exists", False)]
        skipped = [(t, info_map.get(t, {})) for t, _ in candidates if info_map.get(t, {}).get("exists", False)]
        log(f"去重完成：待抓取详情 {len(todo)} 个（已存在/跳过 {len(skipped)} 个），"
            f"耗时 {time.time() - t1:.1f}s", "SUCCESS")
        if skipped:
            log(f"去重命中（已采集，跳过）共 {len(skipped)} 个，前 {min(15, len(skipped))} 个示例：", "INFO")
            for t, info in skipped[:15]:
                log(f"  跳过 {t}  ←  库中已存在: {info.get('matchedTitle') or '?'}  [{info.get('matchType')}]", "INFO")

        # ---------- 阶段 3：并发抓取详情页提取 magnet ----------
        t2 = time.time()
        found = []  # (title, detail_url, magnet)

        async def handle_detail(title, detail_url):
            html = await fetch_html(session, detail_url, semaphore, tag="[详情]", proxy=proxy,
                                    limiter=limiter, delay=args.delay, max_retries=args.max_retries)
            magnet = extract_magnet_from_html(html)
            if not magnet:
                return None  # 提取不到 magnet 的不输出、不入库
            line = f"{title}: {detail_url}: {magnet}"
            print(line, flush=True)
            out_fp.write(line + "\n")
            out_fp.flush()  # 找到即落盘，中途中断也不丢
            return (title, detail_url, magnet)

        detail_results = await asyncio.gather(
            *(handle_detail(t, u) for t, u in todo), return_exceptions=True
        )
        for r in detail_results:
            if isinstance(r, Exception) or r is None:
                continue
            found.append(r)

        log(f"详情页处理完成：成功提取 magnet {len(found)} 个，耗时 {time.time() - t2:.1f}s", "SUCCESS")

        # ---------- 阶段 4：采集记录写入服务器 ----------
        if args.dry_run:
            log(f"[dry-run] 跳过写入服务器，共 {len(found)} 条", "INFO")
        elif legacy_mode:
            log("服务端为旧版本（无批量保存接口），跳过写入 need_view", "WARN")
        elif found:
            url = args.api_base.rstrip("/") + "/api/crawler/need-view/batch-save"
            items = [{"title": t, "magnet": m, "sourceUrl": u} for t, u, m in found]
            total_inserted = 0
            for start in range(0, len(items), args.batch_size):
                chunk = items[start:start + args.batch_size]
                status, text = await api_post(session, url, {"items": chunk}, args.api_key, tag="[保存记录]")
                if status == 200:
                    try:
                        data = json.loads(text)
                        total_inserted += int(data.get("inserted", 0))
                    except Exception:
                        pass
                else:
                    log(f"保存采集记录失败 HTTP {status}: {text[:200]}", "ERROR")
            log(f"采集记录已写入服务器：{total_inserted} 条", "SUCCESS")

    try:
        out_fp.close()
    except Exception:
        pass

    # 按程序结束时间（精确到秒）命名最终文件
    end_ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    final_path = os.path.join(args.output_dir, f"magnet_{end_ts}.txt")
    seq = 1
    while os.path.exists(final_path):
        final_path = os.path.join(args.output_dir, f"magnet_{end_ts}_{seq}.txt")
        seq += 1
    try:
        os.replace(tmp_path, final_path)
        # macOS：临时文件以 "." 开头会被系统打上 hidden 标志，重命名后不会自动清除，
        # 不处理的话最终文件在访达（Finder）里看不到。这里显式取消隐藏。
        try:
            import stat as _stat
            _flags = getattr(os.stat(final_path), "st_flags", 0)
            if _flags & getattr(_stat, "UF_HIDDEN", 0):
                os.chflags(final_path, _flags & ~_stat.UF_HIDDEN)
        except (AttributeError, OSError):
            pass
        with open(final_path, encoding="utf-8") as f:
            n = sum(1 for _ in f)
        log(f"结果已保存到: {os.path.abspath(final_path)}（{n} 条）", "SUCCESS")
    except Exception as e:
        log(f"结果文件重命名失败: {e}", "ERROR")

    log(f"限流统计：429 共 {limiter.rate_limited} 次，结束时请求间隔 {limiter.interval:.2f}s", "INFO")
    log(f"全部完成，总耗时 {time.time() - t0:.1f}s", "SUCCESS")
    return found


def build_parser():
    p = argparse.ArgumentParser(description="JavDB 采集端（AI 优化版）")
    p.add_argument("--pages", type=int, default=DEFAULT_PAGES, help=f"抓取页数（默认 {DEFAULT_PAGES}）")
    p.add_argument("--concurrency", type=int, default=DEFAULT_CONCURRENCY,
                   help=f"并发数（默认 {DEFAULT_CONCURRENCY}）")
    p.add_argument("--min-score", type=float, default=DEFAULT_MIN_SCORE,
                   help=f"最低评分，严格大于（默认 {DEFAULT_MIN_SCORE}）")
    p.add_argument("--min-count", type=int, default=DEFAULT_MIN_COUNT,
                   help=f"最低评价人数，严格大于（默认 {DEFAULT_MIN_COUNT}）")
    p.add_argument("--proxy", default=DEFAULT_PROXY, help="代理地址，例如 http://127.0.0.1:7897")
    p.add_argument("--rps", type=float, default=DEFAULT_RPS,
                   help=f"全局限速：每秒最多请求数，0=不限速（默认 {DEFAULT_RPS}）")
    p.add_argument("--min-interval", type=float, default=DEFAULT_MIN_INTERVAL,
                   help="两次请求最小间隔秒数（默认 0，由 --rps 换算）")
    p.add_argument("--delay", type=float, default=DEFAULT_DELAY,
                   help=f"每次请求前额外等待秒数（默认 {DEFAULT_DELAY}）")
    p.add_argument("--cooldown", type=float, default=DEFAULT_COOLDOWN,
                   help=f"遇到 429 时全局暂停秒数（默认 {DEFAULT_COOLDOWN}）")
    p.add_argument("--max-retries", type=int, default=MAX_RETRIES,
                   help=f"单请求最大重试次数（默认 {MAX_RETRIES}）")
    p.add_argument("--output-dir", default=DEFAULT_OUTPUT_DIR,
                   help=f"磁力链接输出目录（默认 {DEFAULT_OUTPUT_DIR}，文件名 magnet_YYYYmmdd_HHMMSS.txt）")
    p.add_argument("--api-base", default=DEFAULT_API_BASE,
                   help=f"去重服务地址（默认 {DEFAULT_API_BASE}）")
    p.add_argument("--batch-size", type=int, default=DEFAULT_BATCH_SIZE,
                   help=f"每次批量判断/保存的条数（默认 {DEFAULT_BATCH_SIZE}）")
    p.add_argument("--api-key", default=DEFAULT_API_KEY, help="服务端配置的 X-API-Key（未配置则留空）")
    p.add_argument("--dry-run", action="store_true", help="只抓取不写服务器（测试用）")
    return p


def main():
    args = build_parser().parse_args()
    if args.pages < 1 or args.concurrency < 1 or args.batch_size < 1:
        print("--pages / --concurrency / --batch-size 必须 >= 1")
        sys.exit(1)

    log("《佳片有约》 采集端（AI 优化版）", "INFO")
    log(f"去重服务: {args.api_base}，批量大小: {args.batch_size}", "INFO")
    try:
        asyncio.run(crawl(args))
    except KeyboardInterrupt:
        log("用户中断", "WARN")


if __name__ == "__main__":
    main()
