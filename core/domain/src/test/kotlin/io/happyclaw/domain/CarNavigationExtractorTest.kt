package io.happyclaw.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarNavigationExtractorTest {
    @Test fun labelledLinesHandleMarkdownAndKeepTheFirstTwoDistinctPlacesInOrder() {
        val text = "推荐如下：\r\n- **地址：** 上海市浦东新区  世纪大道1号。\r\n" +
            "地址: 上海市浦东新区 世纪大道1号\n2. **地点**：虹桥站\n地址：不应显示的第三站"
        val places = CarNavigationExtractor.extract(text)
        assertEquals(listOf("上海市浦东新区 世纪大道1号", "虹桥站"), places.map { it.query })
        assertEquals(places.map { it.query }, places.map { it.name })
    }

    @Test fun punctuatedBoldAddressDeduplicatesBeforeTakingTwoPlaces() {
        val places = CarNavigationExtractor.extract("地址：**杭州东站**。\n地点：杭州东站\n地址：上海南站")
        assertEquals(listOf(CarDestination("杭州东站", "杭州东站"), CarDestination("上海南站", "上海南站")), places)
        assertEquals("geo:0,0?q=%E6%9D%AD%E5%B7%9E%E4%B8%9C%E7%AB%99", places.first().geoUri)
    }

    @Test fun emphasisAndPunctuationDoNotTurnPlaceholdersIntoDestinations() {
        for (text in listOf("地点：**待定**。", "地址：__暂无__ ；", "地点：**待确认。**", "地点：_TBD_;")) {
            assertTrue(text, CarNavigationExtractor.extract(text).isEmpty())
        }
    }

    @Test fun formattedCoordinatesDeduplicateWithLinksAndInternalAddressCharactersSurvive() {
        val text = "坐标：__（30.20，120.10）__；\ngeo:30.2,120.1\n地址：**A_B 座；南门。**"
        assertEquals(listOf(
            CarDestination("30.2,120.1", "30.2,120.1"), CarDestination("A_B 座；南门", "A_B 座；南门"),
        ), CarNavigationExtractor.extract(text))
    }

    @Test fun namedLinksBareLinksAndMarkedCoordinatesShareOneLimitAndDeduplicateByPosition() {
        val text = "可以去[滨江充电站](geo:30.2000,120.150) 或 <geo:30.2,120.15>\n" +
            "坐标：30.2，120.15\n经纬度: （-33.86, +151.20）\n地点：第三站"
        assertEquals(listOf(
            CarDestination("滨江充电站", "30.2,120.15"), CarDestination("-33.86,151.2", "-33.86,151.2"),
        ), CarNavigationExtractor.extract(text))
    }

    @Test fun multipleLinksOnOneLineAndExactBoundsAreAccepted() {
        val places = CarNavigationExtractor.extract("导航：GEO:-90,180，备选 <geo:90,-180> geo:1,2")
        assertEquals(listOf("-90,180", "90,-180"), places.map { it.query })
        assertEquals("geo:-90,180?q=-90,180", places.first().geoUri)
        assertEquals("geo:90,-180?q=90,-180", places.last().geoUri)
        val zero = CarNavigationExtractor.extract("坐标：(-0.00, 0)").single()
        assertEquals("0,0", zero.query)
        assertEquals("geo:0,0?q=0,0", zero.geoUri)
    }

    @Test fun coordinateUrisKeepBothPairsLiteralAndOnlyAppendAnExplicitLabel() {
        val station = CarNavigationExtractor.extract("导航：[东站](geo:+30.200， 120.10)").single()
        assertEquals("geo:30.2,120.1?q=30.2,120.1(%E4%B8%9C%E7%AB%99)", station.geoUri)
        val bare = CarNavigationExtractor.extract("Location: （-33.860, +151.20）").single()
        assertEquals("geo:-33.86,151.2?q=-33.86,151.2", bare.geoUri)
        assertEquals(bare.geoUri, CarDestination("  ", bare.query).geoUri)
    }

    @Test fun additionalFieldsAcceptExplicitAddressesAndKeepTextCommasEncoded() {
        for (prefix in listOf("目的地", "位置", "导航", "充电站地址", "Address", "Location", "ADDRESS", "location")) {
            val place = CarNavigationExtractor.extract("- **$prefix**:  Station, West。").single()
            assertEquals(prefix, CarDestination("Station, West", "Station, West"), place)
            assertEquals(prefix, "geo:0,0?q=Station%2C%20West", place.geoUri)
        }
    }

    @Test fun additionalFieldsStillRequireSafeNonPlaceholderValuesAndLineStart() {
        for (prefix in listOf("目的地", "位置", "导航", "充电站地址", "Address", "Location")) {
            for (value in listOf("", "**待定**。", "TBD", "Null", "东\u202E站", "intent://maps", "geo:1,2?q=other", "a@b.org")) {
                val line = "$prefix：$value"
                assertTrue(line, CarNavigationExtractor.extract(line).isEmpty())
            }
            assertTrue(prefix, CarNavigationExtractor.extract("其他$prefix：东站").isEmpty())
        }
    }

    @Test fun coordinateLabelsCannotCloseTheLabelOrAppendUriParameters() {
        val place = CarNavigationExtractor.extract("[A+B (W)&q=X#?%20](geo:1,2)").single()
        assertEquals("geo:1,2?q=1,2(A%2BB%20%28W%29%26q%3DX%23%3F%2520)", place.geoUri)
        for (label in listOf("javascript:alert(1)", "东\u202E站", "待定")) {
            val sanitized = CarNavigationExtractor.extract("[$label](geo:1,2)").single()
            assertEquals(label, "geo:1,2?q=1,2", sanitized.geoUri)
        }
        assertEquals("geo:0,0?q=1%2C2%26q%3Dother", CarDestination("East", "1,2&q=other").geoUri)
        assertEquals("geo:0,0?q=91%2C0", CarDestination("East", "91,0").geoUri)
    }

    @Test fun ordinaryProsePlaceholdersUrlsAndCodeAreNotDestinations() {
        for (text in listOf(
            "", "  \n\t", "我住在上海市世纪大道1号，明天再确认地址：虹桥站", "温度 30.1, 40.5", "31.2,121.5",
            "地址：", "地点： ** **", "地址：暂无", "地点：待定", "地址：${"街".repeat(201)}", "地址：东路\u202E1号",
            "邮箱地址：someone@example.org", "地址：https://example.org/geo:1,2", "地址：intent://maps#Intent;end",
            "地址：[点击](javascript:alert(1))", "mygeo:1,2", "`geo:1,2`", "```text\n地址：西湖\ngeo:3,4\n```",
        )) assertTrue(text, CarNavigationExtractor.extract(text).isEmpty())
        assertEquals("西湖", CarNavigationExtractor.extract("~~~\n地点：样例\n~~~\n地点：西湖").single().name)
    }

    @Test fun rejectsOutOfRangeIncompleteOrExtendedCoordinatesWithoutTakingAPrefix() {
        for (bad in listOf("90.000000000001,0", "-91,34", "23,180.1", "0,-181", "1,", "NaN,1", "1,2.3.4",
            "1,2e5", "1,2,3", "1,2?z=4", "0,0?q=other", "1,2#fragment", "1,2;u=22", "1,2%26q=3")) {
            assertTrue(bad, CarNavigationExtractor.extract("[位置](geo:$bad)\n坐标：$bad").isEmpty())
        }
        assertEquals("西湖", CarNavigationExtractor.extract("地址：91,0\ngeo:0,181\n地点：西湖").single().name)
    }

    @Test fun queryIsEncodedOnceWithNoExtraParametersOrFragments() {
        val place = CarNavigationExtractor.extract("地址：东路 A+B &z=9#门?%20/1号").single()
        assertEquals("东路 A+B &z=9#门?%20/1号", place.query)
        assertEquals("geo:0,0?q=%E4%B8%9C%E8%B7%AF%20A%2BB%20%26z%3D9%23%E9%97%A8%3F%2520%2F1%E5%8F%B7", place.geoUri)
    }
}
