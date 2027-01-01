package org.baylist.telegram.handler;

import lombok.AllArgsConstructor;
import org.baylist.dto.telegram.ChatValue;
import org.baylist.dto.telegram.State;
import org.baylist.telegram.handler.config.DialogHandler;
import org.springframework.stereotype.Component;

@Component
@AllArgsConstructor
public class ErrorHandler implements DialogHandler {

	// state ERROR
	@Override
	public void handle(ChatValue chatValue) {
		if (chatValue.isCallback()) {
			chatValue.setReplyText("""
					у-у-упс. что-то пошло не так :(
					
					настоятельная просьба не тыкать кнопочки выше по течению диалога, только ближайшие
					
					/report - сообщить об ошибке
					/menu - в главное меню
					/default - в режим ввода задач
					""");
			chatValue.setState(State.DEFAULT);
		} else {
			chatValue.setReplyText(chatValue.getInputText().startsWith("/")
					? "я не знаю такой команды :("
					: """
					я тут приходил в себя после прошлой ошибки и всё прослушал
					
					теперь я снова в режиме ввода задач
					если это был список - отправь его ещё раз""");
			chatValue.setState(State.DEFAULT);
		}
	}

}
