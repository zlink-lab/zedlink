package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelUsageTest {
    @Test fun rowsAreGroupedByModelAndByProject() {
        fun row(model: String, project: String, input: Int): JSONObject = JSONObject()
            .put("agent", "claude").put("model", model).put("project", project).put("requests", 1).put("input_tokens", input)
        val report = ModelUsageReport.parse(JSONObject().put("scanned_at", 100)
            .put("rows", JSONArray().put(row("big", "/a", 50)).put(row("small", "/a", 5)).put(row("big", "/b", 1))))

        assertEquals(56, report.total.tokens.total)
        assertEquals(3, report.total.requests)
        val models = report.groups(by = ModelUsageDimension.MODEL)
        assertEquals(listOf("big", "small"), models.map { it.name })
        assertEquals(listOf("/a", "/b"), models.first().parts.map { it.name })
        val projects = report.groups(by = ModelUsageDimension.PROJECT)
        assertEquals(listOf(55, 1), projects.map { it.tokens.total })
        assertEquals(listOf("big", "small"), projects.first().parts.map { it.name })
    }

    @Test fun projectTitleIsTheFolderName() {
        assertEquals("app", ModelUsageDimension.PROJECT.title("/home/dev/app/"))
        assertEquals("/", ModelUsageDimension.PROJECT.title("/"))
        assertEquals("/a/b", ModelUsageDimension.MODEL.title("/a/b"))
    }
}
