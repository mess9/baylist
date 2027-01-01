package org.baylist.telegram.handler;

import feign.FeignException;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;
import org.baylist.db.entity.User;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.Commands;
import org.baylist.dto.telegram.ShopList;
import org.baylist.exception.TodoistApiException;
import org.baylist.service.ShopService;
import org.baylist.service.TodoistService;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Список покупок с галочками. Как и подсказки, висит в чате сколько угодно,
 * поэтому его кнопки работают в любом {@link org.baylist.dto.telegram.State} и его не меняют.
 */
@Component
@Slf4j
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
public class ShopHandler implements DialogHandler {

	private static final Duration SHOWN_TTL = Duration.ofDays(1);
	private static final String NO_PROJECT = """
			проект buylist в todoist не существует,
			прошу проследовать в режим первоначальной настройки /start""";

	ShopService shopService;
	TodoistService todoistService;
	/**
	 * Что сейчас показано в сообщениях. При быстрых нажатиях Telegram присылает вместе с кнопкой
	 * список, в котором ещё нет предыдущих галочек, и без этой памяти они бы слетали.
	 */
	Map<MessageKey, Shown> shownLists = new ConcurrentHashMap<>();

	public static boolean isShop(ChatValue chatValue) {
		return chatValue.isCallback()
				? chatValue.getCallbackData().startsWith(Callbacks.SHOP.getCallbackData())
				: chatValue.getInputText().equals(Commands.SHOP.getCommand());
	}

	@Override
	public void handle(ChatValue chatValue) {
		try {
			dispatch(chatValue);
		} catch (TodoistApiException | FeignException e) {
			log.error("Todoist не выполнил запрос из списка покупок", e);
			if (chatValue.isCallback()) {
				chatValue.setCallbackAnswer("Todoist не выполнил запрос, нажми ещё раз. Если не помогает - «обновить»");
			} else {
				chatValue.setReplyText("Todoist не выполнил запрос, попробуй ещё раз чуть позже: /shop");
			}
		}
	}

	private void dispatch(ChatValue chatValue) {
		String data = chatValue.isCallback()
				? chatValue.getCallbackData().substring(Callbacks.SHOP.getCallbackData().length())
				: "";
		if (data.isEmpty()) {
			chooseOwner(chatValue);
			return;
		}

		String[] parts = data.split(":");
		if (parts[1].equals(ShopService.NOTHING)) {
			chatValue.setSilent(true);
			return;
		}

		long ownerId = Long.parseLong(parts[0]);
		// владелец мог за это время удалить пользователя из друзей
		Optional<User> owner = todoistService.checkRecipients(chatValue).stream()
				.filter(u -> u.userId() == ownerId)
				.findAny();
		if (owner.isEmpty()) {
			chatValue.setCallbackAnswer("этот список больше недоступен");
			return;
		}
		apply(chatValue, owner.get(), parts);
	}

	private void chooseOwner(ChatValue chatValue) {
		List<User> owners = todoistService.checkRecipients(chatValue);
		if (owners.isEmpty()) {
			chatValue.setReplyText("списка покупок пока нет, сначала нужно добавить токен todoist: /menu");
		} else if (owners.size() == 1) {
			open(chatValue, owners.getFirst());
		} else {
			chatValue.setReplyText("с чьим списком идём в магазин?");
			chatValue.setReplyKeyboard(shopService.ownersKeyboard(owners));
		}
	}

	private void apply(ChatValue chatValue, User owner, String[] parts) {
		switch (parts[1]) {
			case ShopService.OPEN -> open(chatValue, owner);
			case ShopService.BUY -> mark(chatValue, owner, parts[2], true);
			case ShopService.RETURN -> mark(chatValue, owner, parts[2], false);
			case ShopService.REFRESH -> refresh(chatValue, owner);
			case ShopService.DONE -> done(chatValue, owner);
			default -> log.warn("неизвестная кнопка списка покупок: {}", parts[1]);
		}
	}

	private void open(ChatValue chatValue, User owner) {
		shopService.load(owner).ifPresentOrElse(
				list -> chatValue.setReplyRich(shopService.html(list, owner, chatValue.getUser()),
						shopService.listKeyboard(owner)),
				() -> chatValue.setReplyText(NO_PROJECT));
	}

	private void mark(ChatValue chatValue, User owner, String taskId, boolean bought) {
		shopService.setBought(owner, taskId, bought, chatValue.getChatId());
		shown(chatValue).ifPresentOrElse(
				list -> {
					ShopList marked = list.mark(taskId, bought);
					show(chatValue, owner, marked);
					chatValue.setEditAfterTaps(true);
					chatValue.setCallbackToast(shopService.toast(marked, taskId)); // видно сразу, ещё до правки списка
				},
				() -> refresh(chatValue, owner));
	}

	private void refresh(ChatValue chatValue, User owner) {
		shopService.load(owner).ifPresentOrElse(
				list -> show(chatValue, owner, list),
				() -> chatValue.setEditText(NO_PROJECT));
	}

	private void done(ChatValue chatValue, User owner) {
		shown(chatValue).or(() -> shopService.load(owner)).ifPresentOrElse(
				list -> chatValue.setEditRich(shopService.finalHtml(list, owner, chatValue.getUser()), null),
				() -> chatValue.setEditText(NO_PROJECT));
		shownLists.remove(key(chatValue));
		shopService.finish(owner);
	}

	private void show(ChatValue chatValue, User owner, ShopList list) {
		Instant expired = Instant.now().minus(SHOWN_TTL);
		shownLists.values().removeIf(s -> s.updated().isBefore(expired));
		shownLists.put(key(chatValue), new Shown(list, Instant.now()));
		chatValue.setEditRich(shopService.html(list, owner, chatValue.getUser()), shopService.listKeyboard(owner));
	}

	// после перезапуска бота память пуста, тогда список берётся из самого сообщения
	private Optional<ShopList> shown(ChatValue chatValue) {
		Shown shown = shownLists.get(key(chatValue));
		if (shown != null) return Optional.of(shown.list());

		// у старых сообщений Telegram не присылает содержимое, а списки старого вида были обычным текстом
		return chatValue.getUpdate().getCallbackQuery().getMessage() instanceof Message message
				? Optional.ofNullable(message.getRichMessage()).map(ShopService::parse)
				: Optional.empty();
	}

	private static MessageKey key(ChatValue chatValue) {
		return new MessageKey(chatValue.getChatId(),
				chatValue.getUpdate().getCallbackQuery().getMessage().getMessageId());
	}

	private record MessageKey(long chatId, int messageId) {
	}

	private record Shown(ShopList list, Instant updated) {
	}

}
