package org.petergriffin.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
    "app.api.opencode-key=test-key",
    "app.api.voice-url=http://localhost:8000",
    "app.api.voice-storage-path=build/test-voice-storage"
})
class BackendApplicationTests {

	@Test
	void contextLoads() {
	}

}
