import { runCoreTests } from './core.test.mjs';
import { runAgentTests } from './agent.test.mjs';
import { runLinuxTests } from './linux.test.mjs';
import { runModelTests } from './model.test.mjs';
import { runPreview05Tests } from './preview05.test.mjs';

const corePassed = await runCoreTests();
const agentPassed = await runAgentTests();
const linuxPassed = await runLinuxTests();
const modelPassed = await runModelTests();
const preview05Passed = await runPreview05Tests();

for (const name of [...corePassed, ...agentPassed, ...linuxPassed, ...modelPassed, ...preview05Passed]) {
  console.log(`PASS ${name}`);
}

const total = corePassed.length + agentPassed.length + linuxPassed.length + modelPassed.length + preview05Passed.length;
console.log(
  `\nALL PASSED: ${corePassed.length} core + ${agentPassed.length} agent + ${linuxPassed.length} linux + ${modelPassed.length} model + ${preview05Passed.length} preview05 = ${total} test groups.`
);
