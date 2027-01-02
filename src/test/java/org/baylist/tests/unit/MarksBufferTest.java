package org.baylist.tests.unit;

import com.sun.net.httpserver.HttpServer;
import org.baylist.api.TodoistFeignClient;
import org.baylist.api.TodoistSync;
import org.baylist.config.ApiClientConfig;
import org.baylist.db.entity.User;
import org.baylist.service.MarksBuffer;
import org.baylist.util.convert.ToJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

// настоящий Feign с настройками приложения, но вместо Todoist - локальный сервер
class MarksBufferTest {

	private static final User ME = new User(1L, "Я", null, "token", null, null, false);
	private static final User FRIEND = new User(2L, "Друг", null, "token2", null, null, false);
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private final TelegramClient telegram = mock(TelegramClient.class);
	private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
	private final List<String> headers = new CopyOnWriteArrayList<>();
	private volatile int status = 200;
	private volatile String rejectedTask = "";
	private volatile Runnable duringRequest = () -> {
	};
	private HttpServer server;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/sync", exchange -> {
			String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			headers.add(exchange.getRequestHeaders().getFirst("Content-Type") + " "
					+ exchange.getRequestHeaders().getFirst("Authorization"));
			assertThat(form).startsWith("commands=");
			JsonNode commands = JSON.readTree(URLDecoder.decode(form.substring("commands=".length()), StandardCharsets.UTF_8));
			requests.add(commands);
			duringRequest.run();
			Map<String, Object> result = commands.valueStream().collect(Collectors.toMap(
					c -> c.get("uuid").asString(),
					c -> c.at("/args/id").asString().equals(rejectedTask) ? Map.of("error", "Item not found") : "ok"));
			byte[] body = JSON.writeValueAsBytes(Map.of("sync_status", result, "full_sync", true,
					"full_sync_date_utc", "2027-01-02T01:30:40Z", "sync_token", "t", "temp_id_mapping", Map.of()));
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	@Test
	void marksAreSentTogetherAfterPause() {
		withBuffer(buffer -> {
			buffer.add(ME, "t1", true, 5L);
			buffer.add(ME, "t2", true, 5L);
			buffer.add(FRIEND, "t3", true, 5L);
			buffer.sendDue(Instant.now().plus(MarksBuffer.QUIET).minusSeconds(10));
			assertThat(requests).isEmpty();

			sendLater(buffer);
			sendLater(buffer);

			assertThat(requests.stream().map(MarksBufferTest::tasks))
					.containsExactlyInAnyOrder(List.of("item_close t1", "item_close t2"), List.of("item_close t3"));
			verify(telegram, never()).execute(any(SendMessage.class));
			assertThat(headers).allMatch(h -> h.startsWith("application/x-www-form-urlencoded"))
					.anyMatch(h -> h.endsWith("Bearer token")).anyMatch(h -> h.endsWith("Bearer token2"));
		});
	}

	@Test
	void removedMarkIsNotSent() {
		withBuffer(buffer -> {
			buffer.add(ME, "t1", true, 5L);
			buffer.add(ME, "t1", true, 5L); // двойное нажатие
			buffer.add(ME, "t1", false, 5L);
			buffer.add(ME, "t2", false, 5L);
			buffer.flush(ME);

			assertThat(tasks(requests.getFirst())).containsExactly("item_uncomplete t2");
		});
	}

	// галочку сняли, пока она уже летела в Todoist: её нужно вернуть отдельной командой
	@Test
	void markRemovedDuringRequestIsReturned() {
		withBuffer(buffer -> {
			duringRequest = () -> {
				duringRequest = () -> {
				};
				buffer.add(ME, "t1", false, 5L);
			};
			buffer.add(ME, "t1", true, 5L);
			buffer.flush(ME);

			assertThat(requests.stream().map(MarksBufferTest::tasks))
					.containsExactly(List.of("item_close t1"), List.of("item_uncomplete t1"));
		});
	}

	@Test
	void failedRequestIsRepeatedWithSameUuid() {
		withBuffer(buffer -> {
			status = 503;
			buffer.add(ME, "t1", true, 5L);
			sendLater(buffer);
			status = 200;
			sendLater(buffer);
			sendLater(buffer);

			assertThat(requests).hasSize(2);
			assertThat(requests.get(1)).isEqualTo(requests.get(0));
			verify(telegram, never()).execute(any(SendMessage.class));
		});
	}

	@Test
	void userIsToldWhenTodoistNeverAccepts() {
		withBuffer(buffer -> {
			status = 401;
			buffer.add(ME, "t1", true, 5L);
			IntStream.range(0, MarksBuffer.MAX_ATTEMPTS + 2).forEach(i -> sendLater(buffer));

			assertThat(requests).hasSize(MarksBuffer.MAX_ATTEMPTS);
			assertThat(told()).contains(": 1.");
		});
	}

	@Test
	void userIsToldAboutRejectedMark() {
		withBuffer(buffer -> {
			rejectedTask = "t2";
			buffer.add(ME, "t1", true, 5L);
			buffer.add(ME, "t2", true, 5L);
			sendLater(buffer);
			sendLater(buffer);

			assertThat(requests).hasSize(1);
			assertThat(told()).contains(": 1.");
		});
	}

	@Test
	void bigBatchIsSplitAndStopSendsTheRest() {
		withBuffer(buffer -> IntStream.range(0, 130).forEach(i -> buffer.add(ME, "t" + i, true, 5L)));

		assertThat(requests.stream().map(JsonNode::size)).containsExactly(100, 30);
	}

	private String told() throws Exception {
		ArgumentCaptor<SendMessage> message = ArgumentCaptor.forClass(SendMessage.class);
		verify(telegram).execute(message.capture());
		assertThat(message.getValue().getChatId()).isEqualTo("5");
		return message.getValue().getText();
	}

	private static void sendLater(MarksBuffer buffer) {
		buffer.sendDue(Instant.now().plus(MarksBuffer.MAX_WAIT));
	}

	private static List<String> tasks(JsonNode commands) {
		return commands.valueStream().map(c -> c.get("type").asString() + " " + c.at("/args/id").asString()).toList();
	}

	private void withBuffer(ThrowingConsumer test) {
		new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(FeignAutoConfiguration.class,
						HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class))
				.withUserConfiguration(ApiClientConfig.class)
				.withBean(TelegramClient.class, () -> telegram)
				.withBean(JsonMapper.class, ToJson::getObjectMapper) // как в AppConfig: он строже стандартного
				.withBean(TodoistSync.class)
				.withBean(MarksBuffer.class)
				.withPropertyValues("todoist.baseUrl=http://localhost:" + server.getAddress().getPort())
				.run(context -> {
					assertThat(context).hasNotFailed().hasSingleBean(TodoistFeignClient.class);
					test.accept(context.getBean(MarksBuffer.class));
				});
	}

	private interface ThrowingConsumer {
		void accept(MarksBuffer buffer) throws Exception;
	}
}
