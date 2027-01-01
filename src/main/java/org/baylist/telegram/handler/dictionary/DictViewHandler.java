package org.baylist.telegram.handler.dictionary;

import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.baylist.db.entity.Category;
import org.baylist.db.entity.Variant;
import org.baylist.db.repo.VariantRepository;
import org.baylist.dto.telegram.Callbacks;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.PaginationState;
import org.baylist.service.CommonResponseService;
import org.baylist.service.DictionaryService;
import org.baylist.service.MenuService;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.baylist.dto.Constants.LIMIT_CHAR_FOR_ONE_PAGE;
import static org.baylist.util.Util.escapeHtml;

@Component
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true, level = lombok.AccessLevel.PRIVATE)
public class DictViewHandler implements DialogHandler {

	private static final int HEADER_LENGTH = 500; // запас на название категории и пояснения

	CommonResponseService responseService;
	DictionaryService dictionaryService;
	VariantRepository variantRepository;
	MenuService menuService;
	Map<Long, PaginationState> paginationStateMap = new ConcurrentHashMap<>();


	// state DICT_VIEW
	@Override
	public void handle(ChatValue chatValue) {
		if (chatValue.isCallback()) {
			String callbackData = chatValue.getCallbackData();

			if (callbackData.equals(Callbacks.CANCEL.getCallbackData())) {
				responseService.cancelMessage(chatValue);
				paginationStateMap.remove(chatValue.getUserId());
			} else if (callbackData.equals(Callbacks.DICT_SETTINGS.getCallbackData())) {
				menuService.dictionaryMainMenu(chatValue, true);
				paginationStateMap.remove(chatValue.getUserId());
			} else if (callbackData.startsWith(Callbacks.CATEGORY_CHOICE.getCallbackData())) {
				Category category = getCategoryFromCallback(chatValue.getUserId(), callbackData);
				handleCategoryChoice(chatValue, category, false);
			} else {
				handlePageButton(chatValue, false);
			}
		} else {
			menuService.dictionaryMainMenu(chatValue, false);
		}
	}

	public Category getCategoryFromCallback(Long userId, String callbackData) {
		Long categoryId = Long.parseLong(callbackData.substring(Callbacks.CATEGORY_CHOICE.getCallbackData().length()));
		return dictionaryService.getCategoryByCategoryIdAndUserId(categoryId, userId);
	}

	public void handleCategoryChoice(ChatValue chatValue, Category category, boolean isRemove) {
		List<String> variants = variantRepository.findAllByCategoryId(category.id()).stream().map(Variant::name).toList();
		Map<Integer, List<String>> paginate = paginate(variants);
		paginationStateMap.put(chatValue.getUserId(),
				new PaginationState(1, paginate, category.id(), category.name()));

		sendPaginatedResponse(chatValue, category.name(), paginate, 1, isRemove);
	}

	public void handlePageButton(ChatValue chatValue, boolean isRemove) {
		switch (Callbacks.fromValue(chatValue.getCallbackData())) {
			case DICT_VIEW_PAGINATION_FORWARD -> updatePagination(chatValue, true, isRemove);
			case DICT_VIEW_PAGINATION_BACK -> updatePagination(chatValue, false, isRemove);
			case DICT_VIEW_PAGE_NUMBER -> chatValue.setSilent(true);
			default -> {
			} // кнопка из другого меню, ответит Bot
		}
	}

	private void updatePagination(ChatValue chatValue, boolean forward, boolean isRemove) {
		PaginationState state = paginationStateMap.get(chatValue.getUserId());
		if (state != null) {
			int currentPage = state.getCurrentPage();
			int newPage = forward ? currentPage + 1 : currentPage - 1;

			if (newPage >= 1 && newPage <= state.getPages().size()) {
				state.setCurrentPage(newPage);
				sendPaginatedResponse(chatValue, state.getCategoryName(), state.getPages(), newPage, isRemove);
			} else {
				chatValue.setSilent(true); // дальше страниц нет
			}
		}
	}

	private void sendPaginatedResponse(ChatValue chatValue,
	                                   String categoryName,
	                                   Map<Integer, List<String>> paginate,
	                                   int currentPage,
	                                   boolean isRemove) {
		StringBuilder sb = new StringBuilder();
		InlineKeyboardMarkup markup = null;
		if (paginate.isEmpty()) {
			sb.append("Вариантов для категории - <b>\"").append(escapeHtml(categoryName)).append("\"</b> нет");
		} else {
			sb.append("Варианты для категории - ").append(escapeHtml(categoryName)).append(":\n");
			paginate.get(currentPage).forEach(v -> sb.append("<code>").append(escapeHtml(v)).append("</code>\n"));
			if (isRemove) {
				sb.append("\n<i>введи список вариантов которые нужно удалить, в столбик. один или больше вариантов из этой категории</i>\n");
			}
			List<InlineKeyboardRow> rows = new LinkedList<>();
			rows.add(new InlineKeyboardRow(List.of(
					InlineKeyboardButton.builder()
							.text("<-")
							.callbackData(Callbacks.DICT_VIEW_PAGINATION_BACK.getCallbackData())
							.build(),
					InlineKeyboardButton.builder()
							.text(currentPage + "/" + paginate.size())
							.callbackData(Callbacks.DICT_VIEW_PAGE_NUMBER.getCallbackData())
							.build(),
					InlineKeyboardButton.builder()
							.text("->")
							.callbackData(Callbacks.DICT_VIEW_PAGINATION_FORWARD.getCallbackData())
							.build()
			)));
			markup = new InlineKeyboardMarkup(rows);
		}
		if (markup == null) {
			markup = new InlineKeyboardMarkup(List.of(
					new InlineKeyboardRow(List.of(
							InlineKeyboardButton.builder()
									.text("назад")
									.callbackData(Callbacks.DICT_SETTINGS.getCallbackData())
									.build()))));
		} else {
			markup.getKeyboard().add(new InlineKeyboardRow(List.of(
					InlineKeyboardButton.builder()
							.text("назад")
							.callbackData(Callbacks.DICT_SETTINGS.getCallbackData())
							.build())));
		}

		chatValue.setEditText(sb.toString());
		chatValue.setEditReplyParseModeHtml();
		chatValue.setEditReplyKeyboard(markup);
	}

	private Map<Integer, List<String>> paginate(List<String> inputList) {
		var ref = new Object() {
			int currentPageNum = 1;
			int currentLength = 0;
		};
		return new HashMap<>(inputList.stream().collect(Collectors.groupingBy(str -> {
			int length = str.length() + 1; // и перенос строки
			if (ref.currentLength + length > LIMIT_CHAR_FOR_ONE_PAGE - HEADER_LENGTH) {
				ref.currentPageNum++;
				ref.currentLength = 0;
			}
			ref.currentLength += length;
			return ref.currentPageNum;
		})));
	}

}
