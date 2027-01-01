package org.baylist.tests.unit;

import com.sun.net.httpserver.HttpServer;
import org.baylist.service.suggestion.CategoryClassifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// настоящий Spring AI с настройками из application.yml, но вместо модели - локальный сервер
class CategoryClassifierTest {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final Map<String, Set<String>> DICTIONARY = Map.of(
			"овощи", Set.of("морковь", "капуста"),
			"аптека", Set.of("йод"),
			"пустая", Set.of());

	private final AtomicReference<JsonNode> request = new AtomicReference<>();
	private volatile String answer;
	private HttpServer server;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/v1/chat/completions", exchange -> {
			request.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
			byte[] body = JSON.writeValueAsString(Map.of(
					"id", "1", "object", "chat.completion", "created", 1, "model", "fake",
					"choices", List.of(Map.of("index", 0, "finish_reason", "stop",
							"message", Map.of("role", "assistant", "content", answer)))))
					.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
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
	void tasksAreGroupedByKnownCategoriesOnly() {
		answer = """
				{"items":[{"id":0,"task":"репа","category":"овощи"},{"id":1,"task":"гвозди","category":"не знаю"},
				{"id":2,"task":"клей","category":"выдуманная"},{"id":3,"task":"редис","category":"овощи"},
				{"id":4,"task":"бинт","category":"аптека"},{"id":99,"task":"лишнее","category":"аптека"}]}""";

		withClassifier("key", c -> assertThat(c.classify(List.of("репа", "гвозди", "клей", "Редис", "бинт"), DICTIONARY))
				.isEqualTo(Map.of("овощи", List.of("репа", "Редис"), "аптека", List.of("бинт"))));
	}

	@Test
	void answerWithMixedUpNumbersIsIgnored() {
		answer = """
				{"items":[{"id":0,"task":"бинт","category":"аптека"},{"id":1,"task":"бинт","category":"аптека"}]}""";

		withClassifier("key", c -> assertThat(c.classify(List.of("репа", "бинт"), DICTIONARY))
				.isEqualTo(Map.of("аптека", List.of("бинт"))));
	}

	@Test
	void requestUsesSettingsAndStrictSchema() {
		answer = "{\"items\":[]}";

		withClassifier("key", c -> c.classify(List.of("болт {м6} <x>"), DICTIONARY));

		JsonNode body = request.get();
		assertThat(body.at("/reasoning_effort").asString()).isEqualTo("low");
		assertThat(body.at("/max_completion_tokens").asInt()).isEqualTo(4000);
		assertThat(body.at("/provider/data_collection").asString()).isEqualTo("deny");
		assertThat(body.at("/provider/require_parameters").isBoolean()).isTrue();
		assertThat(body.at("/provider/require_parameters").asBoolean()).isTrue();
		assertThat(body.at("/response_format/json_schema/strict").asBoolean()).isTrue();
		// с категорией впереди остальных полей модель путает задачи местами
		assertThat(body.at("/response_format/json_schema/schema/properties/items/items/properties").propertyNames())
				.containsExactly("id", "task", "category");
		JsonNode allowed = body.at("/response_format/json_schema/schema/properties/items/items/properties/category/enum");
		assertThat(allowed.valueStream().map(JsonNode::asString).toList())
				.containsExactlyInAnyOrder("овощи", "аптека", "пустая", "не знаю");
		assertThat(body.at("/messages/0/content").asString()).contains("- аптека: йод", "- пустая");
		assertThat(body.at("/messages/1/content").asString()).isEqualTo("0. болт {м6} <x>");
	}

	@Test
	void examplesAreLimitedAndSpreadOverAlphabet() {
		answer = "{\"items\":[]}";
		Set<String> words = IntStream.range(0, 100).mapToObj("пример%02d"::formatted)
				.collect(Collectors.toCollection(TreeSet::new));

		withClassifier("key", c -> c.classify(List.of("репа"), Map.of("много", words)));

		String prompt = request.get().at("/messages/0/content").asString();
		assertThat(prompt).contains("- много: пример00, пример05, пример10,").contains("пример95").doesNotContain("пример96");
		assertThat(prompt.split("пример\\d")).hasSize(21);
	}

	@Test
	void wordsSimilarToTasksAreAlwaysInExamples() {
		answer = "{\"items\":[]}";
		Set<String> words = IntStream.range(0, 100).mapToObj("лекарство%02d"::formatted)
				.collect(Collectors.toCollection(TreeSet::new));
		words.add("витамин д");

		withClassifier("key", c -> c.classify(List.of("тест", "Витамины"), Map.of("аптека", words)));

		assertThat(request.get().at("/messages/0/content").asString()).contains("- аптека: витамин д, лекарство00,");
	}

	@Test
	void brokenAnswerIsAnError() {
		answer = "";
		withClassifier("key", c -> assertThatThrownBy(() -> c.classify(List.of("репа"), DICTIONARY)));
		answer = "{\"items\":[{\"id\":0,";
		withClassifier("key", c -> assertThatThrownBy(() -> c.classify(List.of("репа"), DICTIONARY)));
	}

	@Test
	void applicationStartsWithoutKey() {
		withClassifier("", c -> assertThat(c.isConfigured()).isFalse());
		withClassifier("key", c -> assertThat(c.isConfigured()).isTrue());
	}

	private void withClassifier(String key, Consumer<CategoryClassifier> check) {
		new ApplicationContextRunner()
				.withInitializer(new ConfigDataApplicationContextInitializer())
				.withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class,
						OpenAiChatAutoConfiguration.class, ChatClientAutoConfiguration.class))
				.withBean(CategoryClassifier.class)
				.withPropertyValues("spring.ai.openai.api-key=" + key,
						"spring.ai.openai.base-url=http://localhost:" + server.getAddress().getPort() + "/v1")
				.run(context -> {
					assertThat(context).hasNotFailed();
					check.accept(context.getBean(CategoryClassifier.class));
				});
	}
}
