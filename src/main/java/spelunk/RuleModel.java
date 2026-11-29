package spelunk;

import java.io.IOException;

interface RuleModel {
    String id();

    String extract(String prompt, String jsonSchema) throws IOException;
}
