import { runToolsApiTests } from './tools_api.test.mjs';
import { runMockIntegrationTests } from './mock_integration.test.mjs';

const toolsApiPassed = await runToolsApiTests();
const integrationPassed = await runMockIntegrationTests();

for (const name of [...toolsApiPassed, ...integrationPassed]) {
  console.log(`PASS ${name}`);
}

const total = toolsApiPassed.length + integrationPassed.length;
console.log(`\nALL PASSED: ${toolsApiPassed.length} tools-api + ${integrationPassed.length} integration = ${total} tools05 test groups.`);
