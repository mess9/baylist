package org.baylist.tests.unit;

import feign.Request;
import feign.RetryableException;
import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.dto.todoist.api.SyncCommand;
import org.baylist.dto.todoist.api.SyncResponse;
import org.baylist.exception.TodoistApiException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.baylist.util.convert.ToJson.getObjectMapper;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TodoistSyncTest {

	private static final String TOKEN = "Bearer test";

	private final TodoistFeignClient api = mock(TodoistFeignClient.class);
	private final TodoistSync sync = new TodoistSync(api);

	@Test
	void sectionAndTaskGoInOneRequest() {
		when(api.sync(any(), any())).thenAnswer(i -> ok(commands(i.getArgument(1))));
		SyncCommand section = SyncCommand.addSection("еда", "p");

		assertThat(sync.execute(TOKEN, List.of(section, SyncCommand.addTask("хлеб", "p", section.tempId()),
				SyncCommand.addTask("клей", "p", null), SyncCommand.moveTask("t", section.tempId())))).isEmpty();

		JsonNode sent = requests(1).getFirst();
		assertThat(sent.valueStream().map(c -> c.get("type").asString()))
				.containsExactly("section_add", "item_add", "item_add", "item_move");
		String tempId = sent.at("/0/temp_id").asString();
		assertThat(tempId).isNotBlank();
		assertThat(sent.at("/1/args/section_id").asString()).isEqualTo(tempId);
		assertThat(sent.at("/2/args").has("section_id")).isFalse();
		assertThat(sent.at("/3/args/section_id").asString()).isEqualTo(tempId);
		assertThat(sent.get(3).has("temp_id")).isFalse();
	}

	// временный id живёт внутри одного запроса
	@Test
	void secondBatchUsesRealSectionId() {
		SyncCommand section = SyncCommand.addSection("еда", "p");
		when(api.sync(any(), any())).thenAnswer(i -> {
			SyncResponse ok = ok(commands(i.getArgument(1)));
			return new SyncResponse(ok.syncStatus(), Map.of(section.tempId(), "real"));
		});
		List<SyncCommand> commands = new ArrayList<>(List.of(section));
		IntStream.range(0, 120).forEach(i -> commands.add(SyncCommand.addTask("t" + i, "p", section.tempId())));

		sync.execute(TOKEN, commands);

		List<JsonNode> sent = requests(2);
		assertThat(sent.stream().map(JsonNode::size)).containsExactly(100, 21);
		assertThat(sent.get(0).at("/99/args/section_id").asString()).isEqualTo(section.tempId());
		assertThat(sent.get(1).valueStream().map(c -> c.at("/args/section_id").asString())).containsOnly("real");
	}

	@Test
	void failureIsRepeatedWithSameUuid() {
		Request request = Request.create(Request.HttpMethod.POST, "/sync", Map.of(), null, null, null);
		when(api.sync(any(), any()))
				.thenThrow(new RetryableException(503, "", Request.HttpMethod.POST, (Long) null, request))
				.thenAnswer(i -> ok(commands(i.getArgument(1))));

		assertThat(sync.execute(TOKEN, List.of(SyncCommand.addTask("хлеб", "p", null)))).isEmpty();

		List<JsonNode> sent = requests(2);
		assertThat(sent.get(1)).isEqualTo(sent.get(0));
	}

	@Test
	void rejectedCommandsAreReturned() {
		SyncCommand good = SyncCommand.addTask("хлеб", "p", null);
		SyncCommand bad = SyncCommand.addTask("клей", "p", null);
		// пример ошибки из документации Todoist
		when(api.sync(any(), any())).thenReturn(getObjectMapper().readValue("""
				{"full_sync": true, "full_sync_date_utc": "2027-01-02T01:29:40Z", "sync_token": "t", "temp_id_mapping": {},
				"sync_status": {"%s": "ok", "%s": {"error_tag": "INVALID_ARGUMENT_VALUE", "error_code": 20,
				"error": "Invalid argument value", "http_code": 400, "error_extra": {"argument": "content"}}}}
				""".formatted(good.uuid(), bad.uuid()), SyncResponse.class));

		assertThat(sync.execute(TOKEN, List.of(good, bad))).containsExactly(bad);
	}

	@Test
	void answerWithoutStatusIsError() {
		when(api.sync(any(), any())).thenReturn(getObjectMapper().readValue("{\"sync_token\":\"t\"}", SyncResponse.class));

		assertThatThrownBy(() -> sync.execute(TOKEN, List.of(SyncCommand.addTask("хлеб", "p", null))))
				.isInstanceOf(TodoistApiException.class);
	}

	@Test
	void nothingIsSentWithoutCommands() {
		assertThat(sync.execute(TOKEN, List.of())).isEmpty();
		verifyNoInteractions(api);
	}

	private List<JsonNode> requests(int count) {
		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, String>> form = ArgumentCaptor.forClass(Map.class);
		verify(api, times(count)).sync(eq(TOKEN), form.capture());
		return form.getAllValues().stream().map(TodoistSyncTest::commands).toList();
	}

	static JsonNode commands(Map<String, String> form) {
		return getObjectMapper().readTree(form.get("commands"));
	}

	static SyncResponse ok(JsonNode commands) {
		return new SyncResponse(commands.valueStream()
				.collect(Collectors.toMap(c -> c.get("uuid").asString(), c -> "ok")), Map.of());
	}
}
