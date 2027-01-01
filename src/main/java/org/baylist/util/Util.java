package org.baylist.util;

import lombok.experimental.UtilityClass;
import org.baylist.db.entity.User;
import org.telegram.telegrambots.meta.api.objects.Contact;

@UtilityClass
public class Util {

	// для текстов с разметкой: из-за одного "<" в названии Telegram отказывается принимать всё сообщение
	public static String escapeHtml(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

	public static String removeHtml(String text) {
		return text.replaceAll("</?[a-z]+( [^>]*)?>", "")
				.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
	}

	/**
	 * Rich Message обычным текстом: каждый блок с новой строки.
	 */
	public static String richToText(String html) {
		return removeHtml(html
				.replace("<hr/>", "")
				.replaceAll("<h[1-6]>", "\n")
				.replaceAll("</(h[1-6]|p|footer|tg-button-row)>", "\n")
				.replaceAll("</?tg-[^>]*>", "")).strip();
	}

	public static String getName(User user) {
		if (user.lastName() != null) {
			return user.firstName() + " " + user.lastName();
		} else {
			return user.firstName();
		}
	}

	public static String getName(Contact user) {
		if (user.getLastName() != null) {
			return user.getFirstName() + " " + user.getLastName();
		} else {
			return user.getFirstName();
		}
	}


}
