import unittest
from unittest.mock import Mock, patch

from crawler.gying_crawler import (
    fetch_movie_resource_snapshot,
    parse_season,
    find_series_seasons,
    save_source_identity,
    ingest_movie,
    list_my_pan_resources,
    update_pan_resource,
    gying_search_type,
    normalize_search_mode,
    normalize_search_items,
    preserve_existing_resource_source,
    publish_pan_resource,
)


class GyingSearchParserTest(unittest.TestCase):

    def test_maps_search_categories_and_clamps_mode(self):
        self.assertEqual(0, gying_search_type())
        self.assertEqual(1, gying_search_type("mv"))
        self.assertEqual(2, gying_search_type("tv"))
        self.assertEqual(3, gying_search_type("ac"))
        self.assertEqual(1, normalize_search_mode(0))
        self.assertEqual(2, normalize_search_mode("2"))
        self.assertEqual(3, normalize_search_mode(99))

    def test_parses_parallel_search_arrays_and_fills_movie_series(self):
        payload = {
            "l": {
                "daoyan": [
                    "\u53f2\u8482\u6587\u00b7\u65af\u76ae\u5c14\u4f2f\u683c",
                    "Terje Toftenes / Truls Toftenes",
                ],
                "zhuyan": [
                    "\u827e\u7c73\u8389\u00b7\u5e03\u6717\u7279 / "
                    "\u4e54\u4ec0\u00b7\u5965\u5eb7\u7eb3",
                    "Edgar D. Mitchell / Richard Dolan",
                ],
                "info": [
                    "\u7f8e\u56fd / \u5267\u60c5 / \u79d1\u5e7b",
                    "\u632a\u5a01 / \u7eaa\u5f55",
                ],
                "title": [
                    "\u63ed\u79d8\u65e5",
                    "\u4e34\u8fd1\u7684\u63ed\u79d8\u65e5",
                ],
                "name": ["Disclosure Day", "The Day Before Disclosure"],
                "ename": ["The Dish", ""],
                "year": [2026, 2010],
                "d": ["mv", "mv"],
                "i": ["0pEK", "xR48"],
            }
        }

        items = normalize_search_items(payload, "mv", 20)

        self.assertEqual(["0pEK", "xR48"], [item["mid"] for item in items])
        self.assertEqual("\u63ed\u79d8\u65e5", items[0]["title"])
        self.assertEqual(2026, items[0]["year"])
        self.assertEqual(
            ["\u53f2\u8482\u6587\u00b7\u65af\u76ae\u5c14\u4f2f\u683c"],
            items[0]["directors"],
        )
        self.assertEqual("揭秘日", items[0]["seriesName"])
        self.assertEqual(1, items[0]["season"])

    def test_movie_anime_and_tv_series_fields(self):
        for title, kind, expected in [
            ("复仇者联盟2：奥创纪元", "mv", ("复仇者联盟", 2)),
            ("破产姐妹 第六季", "tv", ("破产姐妹", 6)),
            ("星际迷航：奇异新世界 第四季", "tv", ("星际迷航：奇异新世界", 4)),
            ("示例动漫 Season 2", "ac", ("示例动漫", 2)),
            ("1917", "mv", ("1917", 1)),
            ("大明王朝1566", "tv", ("大明王朝1566", 1)),
            ("进击的巨人 第三季 Part.2", "ac", ("进击的巨人", 3)),
            ("进击的巨人 最终季 Part.1", "ac", ("进击的巨人", None)),
            ("Attack on Titan Season 3 Part.2", "ac", ("Attack on Titan", 3)),
            ("Attack on Titan The Final Season Part.1", "ac", ("Attack on Titan", None)),
            ("示例剧 Part.2", "tv", ("示例剧 Part.2", None)),
            ("示例剧 第二十一季", "tv", ("示例剧", 21)),
            ("银翼杀手2049", "mv", ("银翼杀手2049", 1)),
        ]:
            self.assertEqual(expected, parse_season(title, kind))

    @patch("crawler.gying_crawler.fetch_catalog_movies")
    @patch("crawler.gying_crawler.search_movies")
    @patch("crawler.gying_crawler.fetch_movie_metadata")
    def test_star_trek_uses_search_not_twenty_catalog_pages(self, metadata, search, catalog):
        metadata.return_value = {"title": "星际迷航：奇异新世界 第四季"}
        search.return_value = [
            {"typeCode":"tv", "mid":str(n), "title":f"星际迷航：奇异新世界 第{n}季"}
            for n in [1,2,3]
        ] + [{"typeCode":"tv", "mid":"unrelated", "title":"星际迷航：发现号 第一季"}]
        rows = find_series_seasons("tv", "fourth", 20)
        self.assertEqual([1,2,3,4], [row["season"] for row in rows])
        catalog.assert_not_called()
        search.assert_called_once_with("星际迷航：奇异新世界", type_code="tv", mode=3, limit=100)

    def test_movie_installment_number_does_not_change_identity_season(self):
        from unittest.mock import MagicMock
        db = MagicMock()
        db.cursor.return_value.__enter__.return_value.fetchone.return_value = None
        save_source_identity(db, "canonical", "GYING", "mv", "source", 3)
        values = db.cursor.return_value.__enter__.return_value.execute.call_args.args[1]
        self.assertEqual(0, values[4])
        save_source_identity(db, "canonical", "GYING", "tv", "source", 3)
        values = db.cursor.return_value.__enter__.return_value.execute.call_args.args[1]
        self.assertEqual(3, values[4])

    def test_identity_guard_rejects_case_collision_and_other_canonical(self):
        from unittest.mock import MagicMock
        for external, canonical in [("dwXo", "batman"), ("dWXo", "other-canonical")]:
            db = MagicMock()
            cursor = db.cursor.return_value.__enter__.return_value
            cursor.fetchone.return_value = {"external_id": external, "movie_id": canonical}
            with self.assertRaises(ValueError):
                save_source_identity(db, "casablanca", "GYING", "mv", "dWXo", 0)
            self.assertEqual(1, cursor.execute.call_count)  # no upsert that could remap Batman

    @patch("crawler.gying_crawler.fetch_movie_metadata")
    def test_ingest_never_overwrites_case_collision_or_revives_deleted_movie(self, metadata):
        from unittest.mock import MagicMock
        metadata.return_value = {"title": "卡萨布兰卡", "year": 1942}
        for existing in [
            {"id": "dwXo", "status": "ACTIVE", "deleted_at": None},
            {"id": "dWXo", "status": "DELETED", "deleted_at": None},
            {"id": "dWXo", "status": "ACTIVE", "deleted_at": "2026-01-01"},
        ]:
            db = MagicMock()
            cursor = db.cursor.return_value.__enter__.return_value
            cursor.fetchone.return_value = existing
            with self.assertRaises(ValueError):
                ingest_movie(db, "mv", "dWXo", upload_poster=False, target_movie_id="dWXo", include_resources=False)
            self.assertEqual(1, cursor.execute.call_count)
            self.assertIn("FOR UPDATE", cursor.execute.call_args.args[0])
            db.rollback.assert_called_once()
            db.commit.assert_not_called()

    def test_preserves_existing_owned_resource_source(self):
        self.assertEqual(
            "RESOURCE_HUB",
            preserve_existing_resource_source("RESOURCE_HUB"),
        )
        self.assertEqual(
            "GYING_PUBLISHED",
            preserve_existing_resource_source("GYING_PUBLISHED"),
        )
        self.assertEqual("GYING", preserve_existing_resource_source(None))

    @patch("crawler.gying_crawler.site_post")
    def test_publishes_pan_resource_with_current_binding_contract(self, site_post):
        response = Mock()
        response.ok = True
        response.json.return_value = {"code": 200}
        site_post.return_value = response

        result = publish_pan_resource(
            "mv",
            "VeewM",
            "4K/2160P Minions & Monsters (2026)",
            "https://pan.quark.cn/s/example",
        )

        self.assertEqual({"code": 200}, result)
        endpoint, = site_post.call_args.args
        self.assertTrue(endpoint.endswith("/res/pan/add"))
        self.assertFalse(endpoint.endswith("/res/pan/add/mv/VeewM"))
        self.assertEqual(
            {
                "title": "4K/2160P Minions & Monsters (2026)",
                "panurl": "https://pan.quark.cn/s/example",
                "panpw": "",
                "is": "0",
                "binds[0][dir]": "mv",
                "binds[0][id]": "VeewM",
            },
            site_post.call_args.kwargs["data"],
        )
        self.assertEqual(
            "XMLHttpRequest",
            site_post.call_args.kwargs["headers"]["X-Requested-With"],
        )


class GyingMovieSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch("crawler.gying_crawler.TARGET_USER", "owner"))
        self.metadata = self.enterContext(patch(
            "crawler.gying_crawler.fetch_movie_metadata",
            return_value={"title": "测试电影", "name": "Test Movie", "year": 2026},
        ))
        self.response = Mock(status_code=200)
        self.response.json.return_value = {"panlist": []}
        self.site_get = self.enterContext(patch(
            "crawler.gying_crawler.site_get", return_value=self.response,
        ))
        self.account_scan = self.enterContext(patch(
            "crawler.gying_crawler.list_my_pan_resources",
            side_effect=AssertionError("movie snapshots must not scan account resources"),
        ))
        self.account_page = self.enterContext(patch(
            "crawler.gying_crawler.fetch_user_content_page",
            side_effect=AssertionError("movie snapshots must not read account pages"),
        ))

    def tearDown(self):
        self.account_scan.assert_not_called()
        self.account_page.assert_not_called()

    def test_invalid_download_section_preserves_tv_metadata_without_inventing_shares(self):
        from crawler.gying_crawler import fetch_download_resources
        self.metadata.return_value = {"title": "我家有喜", "year": 2012}
        for payload in (0, 1, None, [], "error", True):
            with self.subTest(payload=payload):
                self.response.json.return_value = payload
                snapshot = fetch_movie_resource_snapshot("tv", "fixture")
                self.assertEqual(("我家有喜", 2012), (snapshot["title"], snapshot["year"]))
                self.assertEqual([], snapshot["resources"])
                self.assertEqual([], snapshot["ownResources"])
                with self.assertRaisesRegex(RuntimeError, "resource payload rejected"):
                    fetch_download_resources("tv", "fixture", [], strict=True)
                with self.assertRaisesRegex(RuntimeError, "resource payload rejected"):
                    fetch_movie_resource_snapshot("tv", "fixture", strict_resources=True)
        self.metadata.return_value = None
        self.assertIsNone(fetch_movie_resource_snapshot("tv", "fixture")["title"])

    def test_uses_detail_uploaders_to_identify_own_resources(self):
        self.response.json.return_value = {"panlist": [
            {"id": "owned-quark", "url": "https://pan.quark.cn/s/owned", "user": "owner"},
            {"id": "owned-xunlei", "url": "https://pan.xunlei.com/s/owned", "user": "owner"},
            {"id": "other", "url": "https://pan.quark.cn/s/other", "user": "someone-else", "is_own": True},
            {"id": "unknown", "url": "https://pan.quark.cn/s/unknown", "is_own": True},
        ]}

        snapshot = fetch_movie_resource_snapshot("mv", "MOVIE1")

        self.assertEqual("MOVIE1", snapshot["mid"])
        self.assertEqual("Test Movie", snapshot["titleEn"])
        self.assertEqual(2026, snapshot["year"])
        self.assertEqual(4, len(snapshot["resources"]))
        self.assertEqual(["owned-quark", "owned-xunlei"],
                         [r["source_id"] for r in snapshot["ownResources"]])
        self.assertEqual([True, True, False, False],
                         [r["is_own"] for r in snapshot["resources"]])
        self.metadata.assert_called_once_with("mv", "MOVIE1")
        self.site_get.assert_called_once()
        self.assertTrue(self.site_get.call_args.args[0].endswith("/res/downurl/mv/MOVIE1?tab=pan"))

    def test_identifies_own_resources_from_parallel_detail_arrays(self):
        self.response.json.return_value = {"panlist": {
            "id": ["mine", "theirs"],
            "name": ["我的资源", "其他资源"],
            "url": ["https://pan.quark.cn/s/mine", "https://pan.quark.cn/s/theirs"],
            "user": ["owner", "other"],
            "tname": ["夸克", "夸克"],
        }}

        snapshot = fetch_movie_resource_snapshot("tv", "SERIES1")

        self.assertEqual(2, len(snapshot["resources"]))
        self.assertEqual(["mine"], [r["source_id"] for r in snapshot["ownResources"]])

    def test_empty_detail_does_not_fall_back_to_account_scan(self):
        snapshot = fetch_movie_resource_snapshot("mv", "EMPTY")

        self.assertEqual([], snapshot["resources"])
        self.assertEqual([], snapshot["ownResources"])
        self.site_get.assert_called_once()

    def test_other_uploaders_do_not_trigger_account_fallback(self):
        self.response.json.return_value = {"panlist": [
            {"id": "other", "url": "https://pan.quark.cn/s/other", "user": "other"},
        ]}

        snapshot = fetch_movie_resource_snapshot("mv", "OTHER")

        self.assertEqual(1, len(snapshot["resources"]))
        self.assertEqual([], snapshot["ownResources"])

    def test_missing_target_account_never_claims_unattributed_resources(self):
        self.response.json.return_value = {"panlist": [
            {"id": "unknown", "url": "https://pan.quark.cn/s/unknown"},
        ]}
        with patch("crawler.gying_crawler.TARGET_USER", ""):
            snapshot = fetch_movie_resource_snapshot("mv", "UNKNOWN")

        self.assertEqual([], snapshot["ownResources"])
        self.assertFalse(snapshot["resources"][0]["is_own"])

    def test_repeated_movie_queries_only_read_their_own_detail_resources(self):
        fetch_movie_resource_snapshot("mv", "FIRST")
        fetch_movie_resource_snapshot("tv", "SECOND")

        self.assertEqual(2, self.site_get.call_count)
        self.assertTrue(self.site_get.call_args_list[0].args[0].endswith("/res/downurl/mv/FIRST?tab=pan"))
        self.assertTrue(self.site_get.call_args_list[1].args[0].endswith("/res/downurl/tv/SECOND?tab=pan"))


class GyingExplicitResourceSyncTest(unittest.TestCase):
    @patch("crawler.gying_crawler.site_get")
    def test_account_binding_count_is_per_row_and_never_defaults_to_one(self, get):
        get.return_value.status_code = 200
        get.return_value.json.return_value = {"inlist": {
            "title": ["film"] * 6, "url": ["https://pan.quark.cn/s/example"] * 6,
            "bindcount": [1, 66, 0, True, "1"],
        }}
        rows = list_my_pan_resources()
        self.assertEqual([1, 66, 0, None, None, None], [r["bind_count"] for r in rows])
        self.assertEqual(1, rows[0]["account_page"])

    @patch("crawler.gying_crawler.parse_site_action_response", return_value={"ok": True})
    @patch("crawler.gying_crawler.site_post")
    @patch("crawler.gying_crawler.fetch_user_content_page")
    def test_edit_rechecks_binding_and_original_row_on_last_known_page(self, fetch, post, parse):
        row = dict(source_id="row", title="old", url="original", mid="film", type_code="mv", bind_count=1)
        def edit():
            return update_pan_resource("row", "new", "replacement", type_code="mv", mid="film",
                                       account_page=4, expected_title="old", expected_url="original")
        for changes in ({"bind_count": 66}, {"bind_count": None}, {"mid": "other"},
                        {"title": "changed"}, {"url": "changed"}, {"source_id": "other"}):
            fetch.return_value = {"resources": [dict(row, **changes)]}
            with self.assertRaises(ValueError):
                edit()
        post.assert_not_called()
        fetch.return_value = {"resources": [row]}
        self.assertTrue(edit()["ok"])
        fetch.assert_called_with(4)
        post.assert_called_once()

    @patch("crawler.gying_crawler.fetch_user_content_page")
    def test_explicit_account_sync_still_supports_pagination(self, fetch_page):
        fetch_page.side_effect = [
            {"resources": [{"source_id": "first"}], "page": {"curr": 1, "pages": 2}},
            {"resources": [{"source_id": "second"}], "page": {"curr": 2, "pages": 2}},
        ]

        result = list_my_pan_resources(limit=10)

        self.assertEqual(["first", "second"], [r["source_id"] for r in result])
        self.assertEqual([1, 2], [call.args[0] for call in fetch_page.call_args_list])

    @patch("crawler.gying_crawler.list_my_pan_resources")
    @patch("crawler.gying_crawler.site_post")
    def test_duplicate_publish_hint_is_not_swallowed_or_resubmitted(self, site_post, scan):
        response = Mock(ok=True)
        response.json.return_value = {"code": 400, "msg": "该资源已存在，请勿重复发布"}
        site_post.return_value = response

        with self.assertRaisesRegex(RuntimeError, "该资源已存在，请勿重复发布"):
            publish_pan_resource("mv", "MOVIE1", "电影资源", "https://pan.quark.cn/s/existing")

        site_post.assert_called_once()
        scan.assert_not_called()





class WeeklyPopularTest(unittest.TestCase):
    def test_exact_weekly_scope_and_limit(self):
        import json
        from crawler.gying_crawler import parse_weekly_popular
        for kind in ('mv', 'tv', 'ac'):
            markup = '_obj.inlist=' + json.dumps({'ty': kind, 't': ['甲', '乙'], 'i': ['A1', 'B2']}) + ';_obj.hits={"by":"week"};'
            rows = parse_weekly_popular(kind, markup, 1)
            self.assertEqual(1, len(rows))
            self.assertEqual(kind, rows[0]['typeCode'])
            self.assertEqual('A1', rows[0]['mid'])
            with self.assertRaises(RuntimeError):
                parse_weekly_popular(kind, markup.replace('"week"', '"month"'), 1)
    def test_challenge_and_empty_payload_fail_closed(self):
        from crawler.gying_crawler import parse_weekly_popular
        for markup in ('<title>Verification</title>', '_obj.inlist={"ty":"mv","t":[],"i":[]};_obj.hits={"by":"week"};'):
            with self.assertRaises(RuntimeError):
                parse_weekly_popular('mv', markup, 5)
    @patch('crawler.gying_crawler.site_get')
    def test_fetches_weekly_path_not_all_time_catalog(self, get):
        from crawler.gying_crawler import fetch_weekly_popular
        get.return_value = Mock(status_code=200, text='_obj.inlist={"ty":"tv","t":["测试"],"i":["A1"]};_obj.hits={"by":"week"};')
        self.assertEqual('A1', fetch_weekly_popular('tv')[0]['mid'])
        self.assertTrue(get.call_args.args[0].endswith('/hits/tv/week'))


class GyingCompactBtTest(unittest.TestCase):
    def payload(self):
        return {"hex": "fixture-ticket", "list": {
            "m": ["a" * 40, "B" * 40], "t": ["电影 1080p 中文字幕", "剧集 4K 中英字幕"],
            "u": ["BT1", "BT2"], "k": [0, 0], "s": ["1G", "2G"],
        }}

    def test_real_parallel_shape_generates_magnets_and_downloads_without_bt_requests(self):
        from crawler.gying_crawler import normalize_download_section, BASE_URL
        with patch("crawler.gying_crawler.site_get") as get:
            rows = normalize_download_section(self.payload(), "owned-account")
        self.assertEqual(["MAGNET", "TORRENT", "MAGNET", "TORRENT"], [x["type"] for x in rows])
        self.assertEqual("magnet:?xt=urn:btih:" + "b" * 40, rows[2]["url"])
        self.assertEqual(BASE_URL + "/dbt/BT1/fixture-ticket", rows[1]["url"])
        self.assertEqual(BASE_URL + "/bt/BT1", rows[0]["source_url"])
        self.assertEqual("电影 1080p 中文字幕", rows[0]["title"])
        self.assertTrue(all(x["provider"] == "P2P" and not x["is_own"] for x in rows))
        get.assert_not_called()

    def test_fetch_merges_compact_bt_and_existing_cloud_resources(self):
        from crawler.gying_crawler import fetch_download_resources
        response = Mock(status_code=200)
        response.json.return_value = {"code": 200, "downlist": self.payload(), "panlist": {
            "url": ["https://pan.quark.cn/s/fixture"], "name": ["cloud"], "user": ["owner"],
        }}
        with patch("crawler.gying_crawler.site_get", return_value=response) as get:
            rows = fetch_download_resources("mv", "MOVIE1", [], target_user="")
        self.assertEqual(5, len(rows))
        self.assertEqual(2, sum(x["type"] == "MAGNET" for x in rows))
        self.assertEqual(2, sum(x["type"] == "TORRENT" for x in rows))
        self.assertEqual(1, get.call_count)

    def test_folder_zip_and_missing_ticket_never_become_fake_torrents(self):
        from crawler.gying_crawler import normalize_download_section
        data = self.payload(); data["list"]["k"] = [1, 2]
        self.assertEqual([], normalize_download_section(data))
        data["list"]["k"] = [0, 0]; data.pop("hex")
        self.assertEqual(["MAGNET", "MAGNET"], [r["type"] for r in normalize_download_section(data)])

    def test_invalid_or_encoded_hash_and_misaligned_arrays_fail_closed(self):
        from crawler.gying_crawler import normalize_download_section
        data = self.payload(); data["list"]["m"][0] = "opaque-encrypted-value"
        with self.assertRaises(RuntimeError): normalize_download_section(data)
        data = self.payload(); data["list"]["t"].pop()
        with self.assertRaises(RuntimeError): normalize_download_section(data)

    def test_title_length_and_magnet_identity_stay_stable(self):
        from crawler.gying_crawler import normalize_download_section
        data = self.payload(); before = normalize_download_section(data)[0]["url"]
        data["list"]["t"][0] = "长标题" * 200
        row = normalize_download_section(data)[0]
        self.assertEqual(before, row["url"])
        self.assertEqual(255, len(row["title"]))


    def test_tabbed_resources_preserve_cloud_and_bt_and_reject_failed_tabs(self):
        from crawler.gying_crawler import fetch_download_resources
        pan, bt = Mock(status_code=200), Mock(status_code=200)
        pan.json.return_value = {"code": 200, "panlist": {"id": ["A"], "name": ["Title"],
                                 "user": ["owner"], "url": ["https://pan.quark.cn/s/example"]}}
        bt.json.return_value = {"code": 200, "downlist": self.payload()}
        with patch("crawler.gying_crawler.site_get", side_effect=[pan, bt]) as get:
            rows = fetch_download_resources("tv", "FIRST", [], target_user="", strict=True)
            self.assertEqual(5, len(rows))
            self.assertEqual(["tv/FIRST?tab=pan", "tv/FIRST?tab=bt"],
                             [call.args[0].split("/downurl/")[1] for call in get.call_args_list])
        bt.json.return_value = 0
        with patch("crawler.gying_crawler.site_get", side_effect=[pan, bt, pan, bt]):
            with self.assertRaises(RuntimeError):
                fetch_download_resources("tv", "FIRST", [], strict=True)
            self.assertEqual(1, len(fetch_download_resources("tv", "FIRST", [], target_user="")))

    def test_strict_resource_fetch_rejects_transport_http_json_and_upstream_failures(self):
        from crawler.gying_crawler import fetch_download_resources
        responses = [Mock(status_code=503), Mock(status_code=200)]
        responses[1].json.side_effect = ValueError("fixture HTML login page")
        for payload in ({"code": 401}, {"code": 200}, [], {"code": 403, "downlist": []}):
            response = Mock(status_code=200); response.json.return_value = payload
            responses.append(response)
        for response in responses:
            with self.subTest(response=response), patch("crawler.gying_crawler.site_get", return_value=response):
                with self.assertRaises(RuntimeError):
                    fetch_download_resources("mv", "MOVIE1", [], target_user="", strict=True)
        with patch("crawler.gying_crawler.site_get", side_effect=TimeoutError("fixture timeout")):
            with self.assertRaisesRegex(RuntimeError, "resource request failed"):
                fetch_download_resources("mv", "MOVIE1", [], target_user="", strict=True)

    def test_strict_resource_fetch_accepts_explicit_empty_and_compact_resources(self):
        from crawler.gying_crawler import fetch_download_resources
        for payload, count in (({"code": 200, "downlist": [], "panlist": []}, 0),
                               ({"code": 200, "downlist": self.payload()}, 4)):
            response = Mock(status_code=200); response.json.return_value = payload
            with patch("crawler.gying_crawler.site_get", return_value=response) as get:
                rows = fetch_download_resources("mv", "MOVIE1", [], target_user="", strict=True)
                self.assertEqual(count, len(rows))
                self.assertEqual(1, get.call_count)

    def test_resource_only_api_enables_strict_fetch(self):
        from crawler.gying_crawler import GyingSourceApiHandler
        handler = object.__new__(GyingSourceApiHandler)
        handler.path = "/resources/mv/MOVIE1"
        handler.authorized = Mock(return_value=True)
        handler.send_json = Mock()
        with patch("crawler.gying_crawler.fetch_download_resources", return_value=[]) as fetch:
            handler.do_GET()
        fetch.assert_called_once_with("mv", "MOVIE1", [], target_user="", strict=True)
        handler.send_json.assert_called_once_with(200, {"resources": []})

    def test_strict_bt_expansion_propagates_failure_and_empty_details(self):
        from crawler.gying_crawler import expand_bt_resources, BASE_URL
        resources = [{"url": BASE_URL + "/bt/BT1"}]
        with patch("crawler.gying_crawler.fetch_bt_resources", side_effect=RuntimeError("fixture unavailable")):
            with self.assertRaises(RuntimeError): expand_bt_resources(resources, strict=True)
        with patch("crawler.gying_crawler.fetch_bt_resources", return_value=[]):
            with self.assertRaises(RuntimeError): expand_bt_resources(resources, strict=True)



class P2pReleaseSelectionTest(unittest.TestCase):
    def release(self, identity, title):
        return [{"source_ref": identity, "title": title, "provider": "P2P", "type": kind,
                 "url": ("magnet:?xt=urn:btih:" if kind == "MAGNET" else "https://example.invalid/") + identity}
                for kind in ("MAGNET", "TORRENT")]

    def test_only_one_release_per_resolution_with_chinese_preferred(self):
        from crawler.gying_crawler import select_p2p_versions
        rows = (self.release("a", "Movie.1080p.English") + self.release("b", "Movie.1080p.中文字幕")
                + self.release("c", "Movie.1080p.中英字幕") + self.release("d", "Movie.2160p.HDR")
                + self.release("e", "Movie.720p.中字"))
        result = select_p2p_versions(rows)
        self.assertEqual(["b", "b", "d", "d"], [r["source_ref"] for r in result])
        self.assertEqual(["1080P", "1080P", "4K", "4K"], [r["quality"] for r in result])
        self.assertEqual("中文字幕（来源标注）", result[0]["subtitle"])

    def test_without_explicit_chinese_subtitles_keeps_no_p2p_only_cloud(self):
        from crawler.gying_crawler import select_p2p_versions
        cloud = {"type": "DISK", "provider": "QUARK", "url": "https://pan.quark.cn/s/fixture"}
        rows = self.release("a", "Movie.1080p.国语") + self.release("b", "Movie.4K.无中文字幕")
        self.assertEqual([cloud], select_p2p_versions(rows + [cloud]))

    def test_subtitle_markers_and_negative_labels(self):
        from crawler.gying_crawler import has_chinese_subtitle_label
        for title in ("内嵌中字", "简中", "繁中", "简繁英字幕", "CHS.ENG", "CHT", "Chinese.Subtitles"):
            with self.subTest(title=title): self.assertTrue(has_chinese_subtitle_label({"title": title}))
        for title in ("国语配音", "中文音轨", "中英双语配音", "中英音轨", "无中字", "无字幕", "无中文字幕", "no Chinese subtitles"):
            with self.subTest(title=title): self.assertFalse(has_chinese_subtitle_label({"title": title}))

    def test_only_unsupported_or_unknown_resolution_is_skipped(self):
        from crawler.gying_crawler import select_p2p_versions
        for title in ("Movie.720p.中字", "Movie.8K.中字", "Movie.中文字幕"):
            self.assertEqual([], select_p2p_versions(self.release("a", title)))

    def test_chinese_magnet_only_beats_uncertain_complete_pair(self):
        from crawler.gying_crawler import select_p2p_versions
        rows = self.release("a", "Movie.1080p.English") + self.release("b", "Movie.1080p.中字")[:1]
        rows += self.release("c", "Movie.4K.简中") * 2
        result = select_p2p_versions(rows)
        self.assertEqual(["b", "c", "c"], [r["source_ref"] for r in result])



class AccountTorrentExportTest(unittest.TestCase):
    def rows(self, url):
        return [{"type": "MAGNET", "provider": "P2P", "source_ref": "BT1",
                 "url": "magnet:?xt=urn:btih:" + "a" * 40},
                {"type": "TORRENT", "provider": "P2P", "source_ref": "BT1", "url": url}]

    def test_export_replaces_account_download_with_archive_flag_without_mutating_internal_pair(self):
        from crawler.gying_crawler import export_download_resources
        for url in ("https://www.xn--wcv59z.com/dbt/naWV", "https://mirror.invalid/dbt/BT1/ticket",
                    "https://mirror.invalid/DBT/BT1", "https://mirror.invalid/%64bt/BT1"):
            with self.subTest(url=url):
                internal = self.rows(url)
                public = export_download_resources(internal)
                self.assertEqual(1, len(public)); self.assertTrue(public[0]["archive_torrent"])
                self.assertEqual(internal[0]["url"], public[0]["url"])
                self.assertNotIn("archive_torrent", internal[0]); self.assertEqual(url, internal[1]["url"])
                self.assertNotIn("/dbt", str(public))

    def test_magnet_only_public_torrent_and_cloud_archive_are_preserved(self):
        from crawler.gying_crawler import export_download_resources
        rows = self.rows("https://files.invalid/movie.torrent")
        rows += [{"type": "TORRENT", "provider": "QUARK", "url": "https://pan.quark.cn/s/fixture"}]
        self.assertEqual(rows, export_download_resources(rows))
        self.assertEqual(rows[:1], export_download_resources(rows[:1]))
        self.assertEqual([], export_download_resources(self.rows("https://mirror.invalid/dbt/BT1")[1:]))

    def test_common_ingest_guard_rejects_account_download_even_for_owned_cli_items(self):
        from crawler.gying_crawler import should_ingest_resource
        for owned in (True, False):
            for url in ("https://www.xn--wcv59z.com/dbt/naWV", "https://mirror.invalid/%64bt/BT1"):
                item = {**self.rows(url)[1], "is_own": owned}
                self.assertFalse(should_ingest_resource(item))
        for item in self.rows("https://files.invalid/movie.torrent"):
            self.assertTrue(should_ingest_resource(item))

    def test_torrent_only_subtitle_evidence_survives_export_for_same_bt_and_quality(self):
        from crawler.gying_crawler import select_p2p_versions, export_download_resources
        rows = self.rows("https://www.xn--wcv59z.com/dbt/BT1/ticket")
        rows[0]["title"] = "Movie.1080p"
        rows[1]["title"] = "Movie.1080p.中文字幕"
        selected = select_p2p_versions(rows)
        self.assertEqual(2, len(selected))
        public = export_download_resources(selected)
        self.assertEqual(1, len(public)); self.assertTrue(public[0]["archive_torrent"])
        self.assertEqual("中文字幕（来源标注）", public[0]["subtitle"])
        self.assertEqual("", selected[0]["subtitle"])
        selected[1]["quality"] = "4K"
        self.assertNotIn("archive_torrent", export_download_resources(selected)[0])

    def test_resource_and_bt_endpoints_never_export_account_downloads(self):
        from crawler.gying_crawler import GyingSourceApiHandler
        rows = self.rows("https://www.xn--wcv59z.com/dbt/BT1/ticket")
        for path, fetcher in (("/resources/mv/MOVIE1", "fetch_download_resources"), ("/bt/BT1", "fetch_bt_resources")):
            with self.subTest(path=path):
                handler = object.__new__(GyingSourceApiHandler)
                handler.path = path; handler.authorized = Mock(return_value=True); handler.send_json = Mock()
                with patch("crawler.gying_crawler." + fetcher, return_value=rows): handler.do_GET()
                status, payload = handler.send_json.call_args.args
                self.assertEqual(200, status)
                self.assertEqual(1, len(payload["resources"]))
                self.assertTrue(payload["resources"][0]["archive_torrent"])
                self.assertNotIn("/dbt", str(payload))


class TorrentMetadataFileTest(unittest.TestCase):
    def content(self):
        info = b'd6:lengthi1e4:name1:x12:piece lengthi1e6:pieces20:' + b'x' * 20 + b'e'
        return b'd4:info' + info + b'e', __import__('hashlib').sha1(info).hexdigest()

    def test_info_hash_uses_original_bencoded_bytes(self):
        from crawler.gying_crawler import torrent_info_hash
        data, expected = self.content()
        self.assertEqual(expected, torrent_info_hash(data))

    def test_html_oversized_truncated_and_duplicate_info_are_rejected(self):
        from crawler.gying_crawler import torrent_info_hash
        good, _ = self.content()
        for data in (b'<html>login</html>', b'd' + b'x' * (2 * 1024 * 1024), good[:-1], good + b'extra',
                     b'd4:infod6:pieces20:' + b'x' * 20 + b'e4:infod6:pieces20:' + b'x' * 20 + b'ee'):
            with self.subTest(size=len(data)):
                with self.assertRaises(RuntimeError): torrent_info_hash(data)

    def test_single_line_ending_preserves_hash_but_other_suffixes_are_rejected(self):
        from crawler.gying_crawler import torrent_info_hash
        data, expected = self.content()
        for suffix in (b'\n', b'\r\n'):
            with self.subTest(suffix=suffix):
                self.assertEqual(expected, torrent_info_hash(data + suffix))
        for suffix in (b'\r', b' ', b'\t', b'\n\n', b'\r\n\r\n', b'\nextra', b'\x00'):
            with self.subTest(suffix=suffix):
                with self.assertRaises(RuntimeError):
                    torrent_info_hash(data + suffix)

    def resources(self, expected):
        from crawler.gying_crawler import BASE_URL
        return [{"type": "MAGNET", "source_ref": "BT1", "url": "magnet:?xt=urn:btih:" + expected},
                {"type": "TORRENT", "source_ref": "BT1", "url": BASE_URL + "/dbt/BT1/ticket"}]

    def test_download_is_bounded_verified_and_has_no_redirects(self):
        from crawler.gying_crawler import fetch_torrent_file
        data, expected = self.content()
        response = Mock(status_code=200, content=data)
        with patch("crawler.gying_crawler.fetch_download_resources", return_value=self.resources(expected)),              patch("crawler.gying_crawler.site_get", return_value=response) as get:
            result = fetch_torrent_file("mv", "MOVIE1", "BT1")
        self.assertEqual(expected, result["infoHash"])
        self.assertEqual(data, __import__('base64').b64decode(result["dataBase64"]))
        self.assertFalse(get.call_args.kwargs["allow_redirects"])
        self.assertTrue(get.call_args.kwargs["stream"])
        self.assertEqual(2 * 1024 * 1024, get.call_args.kwargs["max_response_bytes"])
        response.close.assert_called_once()

    def test_download_removes_line_ending_and_hashes_the_uploaded_bytes(self):
        import base64
        import hashlib
        from crawler.gying_crawler import fetch_torrent_file
        data, expected = self.content()
        for suffix in (b'\n', b'\r\n'):
            response = Mock(status_code=200, content=data + suffix)
            with self.subTest(suffix=suffix), patch(
                "crawler.gying_crawler.fetch_download_resources", return_value=self.resources(expected)
            ), patch("crawler.gying_crawler.site_get", return_value=response):
                result = fetch_torrent_file("mv", "MOVIE1", "BT1")
            self.assertEqual(expected, result["infoHash"])
            self.assertEqual(data, base64.b64decode(result["dataBase64"]))
            self.assertEqual(len(data), result["size"])
            self.assertEqual(hashlib.sha256(data).hexdigest(), result["sha256"])
            response.close.assert_called_once()

    def test_download_refuses_hash_mismatch_and_redirect_status(self):
        from crawler.gying_crawler import fetch_torrent_file
        data, expected = self.content()
        for status, info_hash in ((302, expected), (200, "a" * 40)):
            response = Mock(status_code=status, content=data)
            with patch("crawler.gying_crawler.fetch_download_resources", return_value=self.resources(info_hash)),                  patch("crawler.gying_crawler.site_get", return_value=response):
                with self.assertRaises(RuntimeError): fetch_torrent_file("mv", "MOVIE1", "BT1")
            response.close.assert_called_once()

    def test_download_denies_untrusted_endpoint_before_request(self):
        from crawler.gying_crawler import fetch_torrent_file
        _, expected = self.content(); resources = self.resources(expected)
        resources[1]["url"] = "http://127.0.0.1/private.torrent"
        with patch("crawler.gying_crawler.fetch_download_resources", return_value=resources),              patch("crawler.gying_crawler.site_get") as get:
            with self.assertRaises(RuntimeError): fetch_torrent_file("mv", "MOVIE1", "BT1")
        get.assert_not_called()


class PosterIngestContractTest(unittest.TestCase):
    def setUp(self):
        from contextlib import ExitStack
        from unittest.mock import MagicMock
        from crawler import gying_crawler as source

        self.source = source
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.db = MagicMock()
        self.cursor = self.db.cursor.return_value.__enter__.return_value
        self.cursor.fetchone.return_value = None
        self.client = stack.enter_context(patch.object(source, 'get_minio_client')).return_value
        self.client.list_objects.return_value = []
        self.session = stack.enter_context(patch.object(source, 'get_image_session')).return_value
        stack.enter_context(patch.object(source.time, 'sleep'))
        self.metadata = stack.enter_context(patch.object(source, 'fetch_movie_metadata', return_value={'title': 'Fixture'}))
        stack.enter_context(patch.object(source, '_BUCKET_READY', True))
        stack.enter_context(patch.object(source, 'IMAGE_SIZES', ('384', '256')))
        stack.enter_context(patch.object(source, 'IMAGE_MAX_ATTEMPTS', 3))
        stack.enter_context(patch('builtins.print'))

    def handler(self):
        handler = Mock(path='/ingest')
        handler.authorized.return_value = True
        handler.read_json.return_value = {'typeCode': 'mv', 'mid': 'fixture', 'includeResources': False}
        return handler

    def test_last_variant_final_retry_can_still_store_the_original_bytes(self):
        import io
        import requests

        body = b'\x89PNG\r\n\x1a\n' + b'fixture'
        response = requests.Response()
        response.status_code = 200
        response.raw = io.BytesIO(body)
        self.session.get.side_effect = [requests.exceptions.SSLError('EOF')] * 23 + [response]
        result = self.source.ingest_movie(self.db, 'mv', 'fixture', include_resources=False)
        expected = [f'https://img.1234cdn.com/img/mv/fixture/{size}.{extension}' for size in ('384', '256')
                    for extension in ('avif', 'webp', 'jpg', 'png') for attempt in range(3)]
        self.assertEqual(expected, [call.args[0] for call in self.session.get.call_args_list])
        self.assertEqual('mv/fixture/256.png', result['posterUrl'])
        self.assertTrue(result['posterStored'])
        self.client.put_object.assert_called_once()
        written = self.client.put_object.call_args
        self.assertEqual(result['posterUrl'], written.args[1])
        self.assertEqual(body, written.args[2].read())
        self.assertEqual('image/png', written.kwargs['content_type'])
        self.db.commit.assert_called_once()

    def test_timeout_keeps_existing_poster_and_still_commits_metadata(self):
        import requests

        self.cursor.fetchone.side_effect = [
            {"id": "fixture", "status": "ACTIVE", "deleted_at": None},
            None,
        ]
        self.session.get.side_effect = requests.Timeout('read timed out')
        result = self.source.ingest_movie(self.db, 'mv', 'fixture', include_resources=False)
        self.assertFalse(result['posterStored'])
        self.assertIsNone(result['posterUrl'])
        self.client.put_object.assert_not_called()
        upsert, = [call for call in self.cursor.execute.call_args_list if 'INSERT INTO movie_metadata' in call.args[0]]
        statement, values = upsert.args
        self.assertIn('poster_url=COALESCE(VALUES(poster_url),poster_url)', ''.join(statement.split()))
        columns = statement.split('(', 1)[1].split(')', 1)[0].replace('\n', '').split(',')
        self.assertIsNone(values[[column.strip() for column in columns].index('poster_url')])
        self.db.commit.assert_called_once()
        self.db.rollback.assert_not_called()

    def test_unavailable_database_has_no_upstream_or_storage_side_effects(self):
        handler = self.handler()
        with patch.object(self.source, '_DB_POOL', self.source.DbConnectionPool()), \
             patch.object(self.source, 'get_db_connection', side_effect=RuntimeError('unavailable')):
            self.source.GyingSourceApiHandler.do_POST(handler)
        self.assertEqual(502, handler.send_json.call_args.args[0])
        self.metadata.assert_not_called()
        self.client.list_objects.assert_not_called()
        self.session.get.assert_not_called()
        self.client.put_object.assert_not_called()

    def test_poster_wait_preserves_ingest_concurrency_limit(self):
        handler = self.handler()
        pool = self.source.DbConnectionPool(max_connections=1, acquire_timeout=0)
        self.addCleanup(pool.close_all)
        second = self.handler()
        second.read_json.return_value['mid'] = 'other'

        def during_download(type_code, movie_id):
            if movie_id == 'fixture':
                self.source.GyingSourceApiHandler.do_POST(second)
            return None

        with patch.object(self.source, '_DB_POOL', pool), \
             patch.object(self.source, 'get_db_connection', return_value=self.db), \
             patch.object(self.source, 'upload_image_by_pattern', side_effect=during_download) as download:
            self.source.GyingSourceApiHandler.do_POST(handler)

        self.assertEqual(502, second.send_json.call_args.args[0])
        self.assertEqual(200, handler.send_json.call_args.args[0])
        self.metadata.assert_called_once_with('mv', 'fixture')
        download.assert_called_once_with('mv', 'fixture')
        self.db.commit.assert_called_once()

    def test_ingest_write_error_rolls_back_and_discards_connection(self):
        handler = self.handler()
        self.client.list_objects.return_value = [Mock(object_name='mv/fixture/384.avif')]
        self.cursor.execute.side_effect = [None, RuntimeError('upsert failed')]
        pool = self.source.DbConnectionPool(max_connections=1, acquire_timeout=0)
        self.addCleanup(pool.close_all)
        replacement = Mock(open=True)
        with patch.object(self.source, '_DB_POOL', pool), \
             patch.object(self.source, 'get_db_connection', side_effect=[self.db, replacement]):
            self.source.GyingSourceApiHandler.do_POST(handler)
            self.assertEqual(502, handler.send_json.call_args.args[0])
            self.db.rollback.assert_called_once()
            self.db.commit.assert_not_called()
            self.db.close.assert_called_once()
            with pool.connection() as next_connection:
                self.assertIs(replacement, next_connection)

    def test_disconnected_client_after_commit_does_not_repeat_the_write(self):
        from contextlib import suppress

        handler = self.handler()
        self.client.list_objects.return_value = [Mock(object_name='mv/fixture/384.avif')]
        pool = self.source.DbConnectionPool()
        self.addCleanup(pool.close_all)

        def disconnect(status, payload):
            self.db.commit.assert_called_once()
            raise BrokenPipeError('client disconnected')

        handler.send_json.side_effect = disconnect
        with patch.object(self.source, '_DB_POOL', pool), patch.object(self.source, 'get_db_connection', return_value=self.db):
            with suppress(BrokenPipeError):
                self.source.GyingSourceApiHandler.do_POST(handler)
        self.assertEqual(200, handler.send_json.call_args_list[0].args[0])
        self.assertEqual(1, self.metadata.call_count)
        self.session.get.assert_not_called()
        self.db.commit.assert_called_once()
        self.db.rollback.assert_not_called()


class CrawlerOptimizationTest(unittest.TestCase):
    def test_minio_singleton_list_objects_and_cookie_free_image_session(self):
        import io
        import requests
        from crawler import gying_crawler as source

        fake_client = Mock()
        fake_client.bucket_exists.return_value = True
        existing_obj = Mock(object_name="mv/EXIST/256.webp")
        fake_client.list_objects.return_value = [existing_obj]

        with patch.object(source, "_MINIO_CLIENT", None), \
             patch.object(source, "_BUCKET_READY", False), \
             patch.object(source, "Minio", return_value=fake_client) as minio_ctor:
            self.assertEqual("mv/EXIST/256.webp", source.upload_image_by_pattern("mv", "EXIST"))
            self.assertEqual("mv/EXIST/256.webp", source.upload_image_by_pattern("mv", "EXIST"))
            minio_ctor.assert_called_once()
            fake_client.bucket_exists.assert_called_once_with(source.MINIO_BUCKET)
            fake_client.stat_object.assert_not_called()
            self.assertEqual(2, fake_client.list_objects.call_count)

        fake_client.list_objects.return_value = []
        png_bytes = b"\x89PNG\r\n\x1a\n" + b"\x00" * 16
        img_resp = requests.Response()
        img_resp.status_code = 200
        img_resp.headers["Content-Type"] = "image/png"
        img_resp.raw = io.BytesIO(png_bytes)
        img_resp.close = Mock(wraps=img_resp.close)

        oversized_resp = requests.Response()
        oversized_resp.status_code = 200
        oversized_resp.headers["Content-Length"] = str(source.IMAGE_MAX_BYTES + 1)
        oversized_resp.raw = io.BytesIO(b"x")
        oversized_resp.close = Mock(wraps=oversized_resp.close)

        with patch.object(source, "_MINIO_CLIENT", fake_client), \
             patch.object(source, "_BUCKET_READY", True), \
             patch.object(source, "_IMAGE_SESSION", None), \
             patch.object(source, "COOKIE_STR", "app_auth=secret-cookie"), \
             patch.object(source, "IMAGE_SIZES", ("384",)), \
             patch.object(source, "IMAGE_EXTENSIONS", ("avif", "png")):
            image_session = source.get_image_session()
            self.assertNotIn("Cookie", image_session.headers)
            self.assertEqual(0, len(image_session.cookies))
            with patch.object(image_session, "get", side_effect=[oversized_resp, img_resp]) as img_get:
                uploaded = source.upload_image_by_pattern("mv", "NEW1")
            self.assertEqual("mv/NEW1/384.png", uploaded)
            for call in img_get.call_args_list:
                self.assertTrue(call.kwargs["stream"])
                self.assertNotIn("Cookie", call.kwargs["headers"])
            oversized_resp.close.assert_called_once()
            img_resp.close.assert_called_once()
            fake_client.put_object.assert_called_once()

    def test_rate_limit_sleeps_outside_session_lock_and_deduplicates_pow(self):
        import io
        import threading
        import requests
        from crawler import gying_crawler as source

        sleep_calls = []
        def fake_sleep(seconds):
            sleep_calls.append(seconds)

        with patch.object(source, "SITE_REQUEST_INTERVAL_SECONDS", 1.0), \
             patch.object(source, "_SITE_LAST_REQUEST_AT", 0.0), \
             patch.object(source.time, "monotonic", side_effect=[10.0, 10.1, 10.2]), \
             patch.object(source.time, "sleep", side_effect=fake_sleep):
            source.wait_for_site_request_slot()
            source.wait_for_site_request_slot()
            source.wait_for_site_request_slot()
        self.assertEqual([0.9, 1.8], [round(x, 2) for x in sleep_calls])

        barrier = threading.Barrier(2)
        pow_calls = []
        def make_resp(body):
            resp = requests.Response()
            resp.status_code = 200
            resp.encoding = "utf-8"
            resp.raw = io.BytesIO(body)
            return resp

        session = Mock()
        first_hit = threading.local()
        def fake_get(url, **kwargs):
            if not getattr(first_hit, "seen", False):
                first_hit.seen = True
                barrier.wait(timeout=5)
                return make_resp(b'{"code":419}')
            return make_resp(b'{"code":200}')
        session.get.side_effect = fake_get

        def fake_pow(sess, url):
            pow_calls.append(url)
            return True

        results = []
        with patch.object(source, "get_site_session", return_value=session), \
             patch.object(source, "wait_for_site_request_slot"), \
             patch.object(source, "solve_browser_pow", side_effect=fake_pow):
            threads = [threading.Thread(target=lambda: results.append(source.site_get("https://fixture.invalid/x").text))
                       for _ in range(2)]
            for thread in threads:
                thread.start()
            for thread in threads:
                thread.join(timeout=5)
        self.assertEqual(['{"code":200}', '{"code":200}'], results)
        self.assertEqual(1, len(pow_calls))

    def test_reset_site_session_closes_old_session_on_ingest_retry(self):
        from unittest.mock import MagicMock
        from crawler import gying_crawler as source

        old_session = Mock()
        with patch.object(source, "_SITE_SESSION", old_session), \
             patch.object(source, "fetch_movie_metadata", return_value=None), \
             patch.object(source.time, "sleep"):
            with self.assertRaises(RuntimeError):
                source.ingest_movie(MagicMock(), "mv", "MISS1", upload_poster=False, include_resources=False)
        old_session.close.assert_called_once()

    def test_db_connection_pool_reuses_pings_discards_on_error_and_closes(self):
        from crawler import gying_crawler as source

        created = []
        def factory():
            conn = Mock(open=True)
            created.append(conn)
            return conn

        pool = source.DbConnectionPool(max_connections=2, acquire_timeout=1)
        with patch.object(source, "get_db_connection", side_effect=factory):
            with pool.connection() as conn1:
                self.assertIs(created[0], conn1)
            with pool.connection() as conn2:
                self.assertIs(created[0], conn2)
                conn2.ping.assert_called_once_with(reconnect=True)
            with self.assertRaises(RuntimeError):
                with pool.connection() as conn3:
                    self.assertIs(created[0], conn3)
                    raise RuntimeError("boom")
            created[0].close.assert_called_once()
            with pool.connection() as conn4:
                self.assertIs(created[1], conn4)
            pool.close_all()
            created[1].close.assert_called_once()

    def test_ingest_movie_batches_existing_resource_link_lookup(self):
        from unittest.mock import MagicMock
        from crawler import gying_crawler as source

        db = MagicMock()
        cursor = db.cursor.return_value.__enter__.return_value
        cursor.fetchone.side_effect = [None, None]
        cursor.fetchall.return_value = [
            {"id": 10, "url": "https://pan.quark.cn/s/existing", "source": "RESOURCE_HUB"},
        ]
        cursor.lastrowid = 11
        resources = [
            {"url": "https://pan.quark.cn/s/existing", "title": "Existing", "provider": "QUARK", "type": "DISK", "is_own": True},
            {"url": "https://pan.quark.cn/s/new1", "title": "New 1", "provider": "QUARK", "type": "DISK", "is_own": True},
            {"url": "https://pan.quark.cn/s/new2", "title": "New 2", "provider": "QUARK", "type": "DISK", "is_own": True},
        ]
        with patch.object(source, "fetch_movie_metadata", return_value={"title": "Test", "year": 2026}), \
             patch.object(source, "fetch_download_resources", return_value=resources):
            result = source.ingest_movie(db, "mv", "BATCH1", upload_poster=False, include_resources=True)
        self.assertEqual(2, result["resourcesInserted"])
        self.assertEqual(1, result["resourcesUpdated"])
        select_calls = [call.args[0] for call in cursor.execute.call_args_list
                        if "FROM resource_link" in call.args[0]]
        self.assertEqual(1, len(select_calls))

    def test_http11_keep_alive_is_pow_fast_path_raw_decode_and_crawl_dedup(self):
        import http.client
        import threading
        from crawler import gying_crawler as source

        # HTTP/1.1 keep-alive reuses a single TCP connection across requests
        server = source.BoundedThreadingHTTPServer(("127.0.0.1", 0), source.GyingSourceApiHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
            try:
                for _ in range(2):
                    conn.request("GET", "/health")
                    resp = conn.getresponse()
                    self.assertEqual(200, resp.status)
                    self.assertEqual(11, resp.version)
                    self.assertIsNotNone(resp.getheader("Content-Length"))
                    self.assertEqual(b'{"ok": true}', resp.read())
            finally:
                conn.close()
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)

        # is_pow_challenge_response skips resp.json() on normal HTML pages
        html_resp = Mock(text="<html><body>Movie 419</body></html>", headers={"Content-Type": "text/html"})
        html_resp.json.side_effect = AssertionError("must not call json() on HTML")
        self.assertFalse(source.is_pow_challenge_response(html_resp))

        # extract_js_assignment_json uses raw_decode and preserves edge cases
        self.assertEqual(
            {"title": "a}b", "nested": {"x": 1}},
            source.extract_js_assignment_json('var x=1; _obj.d = {"title": "a}b", "nested": {"x": 1}}; _obj.end=1;', "_obj.d"),
        )
        self.assertIsNone(source.extract_js_assignment_json("_obj.d = {invalid};", "_obj.d"))
        self.assertIsNone(source.extract_js_assignment_json("no assignment here", "_obj.d"))

        # select_p2p_versions evaluates has_chinese_subtitle_label once per unique item type
        with patch.object(source, "has_chinese_subtitle_label", wraps=source.has_chinese_subtitle_label) as sub_check:
            selected = source.select_p2p_versions([
                {"source_ref": "BT1", "title": "Movie.1080p.中文字幕", "provider": "P2P", "type": "MAGNET", "url": "magnet:?xt=urn:btih:" + "a" * 40},
                {"source_ref": "BT1", "title": "Movie.1080p.中文字幕", "provider": "P2P", "type": "MAGNET", "url": "magnet:?xt=urn:btih:" + "a" * 40},
            ])
        self.assertEqual(1, len(selected))
        self.assertEqual(1, sub_check.call_count)

        # crawl_user_content reuses fetch_user_content_page and ingest_movie
        page_payload = {
            "resources": [
                {"mid": "M1", "type_code": "mv", "movie_title": "Movie 1", "title": "Link 1", "url": "https://pan.quark.cn/s/1"},
                {"mid": "M1", "type_code": "mv", "movie_title": "Movie 1", "title": "Link 2", "url": "https://pan.quark.cn/s/2"},
            ],
            "page": {"curr": 1, "pages": 1},
        }
        fake_db = Mock()
        with patch.object(source, "fetch_user_content_page", return_value=page_payload) as fetch_page, \
             patch.object(source, "ingest_movie") as ingest_mock:
            source.crawl_user_content(fake_db)
        fetch_page.assert_called_once_with(1)
        ingest_mock.assert_called_once_with(
            fake_db, "mv", "M1", upload_poster=True, include_resources=True,
            fallback_resources=page_payload["resources"],
        )

if __name__ == "__main__":
    unittest.main()
