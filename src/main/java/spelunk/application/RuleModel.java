package spelunk.application;

import java.io.IOException;

public interface RuleModel {
    String id();

    String extract(String prompt, String jsonSchema) throws IOException;
}
