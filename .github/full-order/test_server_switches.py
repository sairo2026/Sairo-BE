import unittest

from server_switches import OFF_BOTH, OFF_MEMBER, OFF_OPERATOR, judge

SHA = 'ab' * 20
OFF = ('false', 'false', '52428800', '1')
ON = ('true', 'true', '209715200', '1')
NAMES = ('SAIRO_MIGRATION_SESSIONS_ENABLED', 'SAIRO_IMPORT_LARGE_UPLOAD_ENABLED', 'SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES', 'SAIRO_MIGRATION_PREVIEW_SLOTS')
MEMBER = '-Xmx1024m -XX:+ExitOnOutOfMemoryError -XX:+UnlockDiagnosticVMOptions -XX:GCLockerRetryAllocationCount=1000'
OPERATOR = '-Xmx384m -XX:+ExitOnOutOfMemoryError'


def server(name, values, java, image=SHA):
    off = OFF_BOTH + (OFF_OPERATOR if '-ops' in name else OFF_MEMBER)
    return [f'S|{name}|{image}', *(f'{key}={value}' for key, value in zip(NAMES, values)),
            *(f'{key}=false' for key in off), 'JAVA_TOOL_OPTIONS=' + java]


def text(values, *more, member=None, last='end reached'):
    return '\n'.join([*(member or server('sairo-api-1', values, MEMBER)), *server('sairo-api-ops-1', values, OPERATOR), *more, last])


class ServerSwitchesTest(unittest.TestCase):
    def code(self, *words, on=False, **more):
        return judge(text(*words, **more), SHA, on)[0]

    def test_right(self):
        self.assertEqual(judge(text(OFF), SHA, False), (0, ['모두 맞음']))
        self.assertEqual(judge(text(ON), SHA, True), (0, ['모두 맞음']))

    def test_the_other_state(self):
        self.assertEqual(self.code(ON), 1)
        self.assertEqual(self.code(OFF, on=True), 1)

    def test_one_value_differs(self):
        for right, wrong, on in ((OFF, ON, False), (ON, OFF, True)):
            for place in range(3):
                values = list(right)
                values[place] = wrong[place]
                self.assertEqual(self.code(right, on=on, member=server('sairo-api-1', values, MEMBER)), 1, values)
            self.assertEqual(self.code(right, on=on, member=server('sairo-api-1', (*right[:3], '2'), MEMBER)), 1)

    def test_one_value_is_missing(self):
        for name in (*NAMES, 'JAVA_TOOL_OPTIONS'):
            member = [line for line in server('sairo-api-1', OFF, MEMBER) if not line.startswith(name)]
            self.assertEqual(self.code(OFF, member=member), 1, name)

    def test_switches_that_stay_off(self):
        self.assertEqual(len({*OFF_BOTH, *OFF_MEMBER, *OFF_OPERATOR}), 12)
        for on, values in ((False, OFF), (True, ON)):
            whole = text(values).split('\n')
            for at, line in enumerate(whole):
                name = line.split('=')[0]
                if name not in OFF_BOTH + OFF_MEMBER + OFF_OPERATOR:
                    continue
                for changed in ([name + '=true'], [name + '='], []):
                    code, notes = judge('\n'.join(whole[:at] + changed + whole[at + 1:]), SHA, on)
                    self.assertEqual((code, len(notes)), (1, 1), (name, changed))
                    self.assertIn(name, notes[0])
            self.assertEqual(sum('=false' in line for line in whole), 18 + 4 * (not on))

    def test_switch_of_the_other_server(self):
        for names, place in ((OFF_OPERATOR, 'sairo-api-1'), (OFF_MEMBER, 'sairo-api-ops-1')):
            for name in names:
                whole = text(OFF).split('\n')
                whole.insert(whole.index(f'S|{place}|{SHA}') + 1, name + '=false')
                self.assertEqual(judge('\n'.join(whole), SHA, False)[0], 1, name)

    def test_member_java(self):
        for java in (MEMBER.replace('1024', '640'), MEMBER.replace('=1000', '=100'), OPERATOR):
            self.assertEqual(self.code(OFF, member=server('sairo-api-1', OFF, java)), 1, java)

    def test_number_of_servers(self):
        self.assertEqual(self.code(OFF, *server('sairo-api-alt-1', OFF, MEMBER)), 1)
        self.assertEqual(self.code(OFF, *server('sairo-api-alt-1', OFF, MEMBER), *server('sairo-api-ops-alt-1', OFF, OPERATOR)), 1)
        self.assertEqual(self.code(OFF, member=server('sairo-api-ops-alt-1', OFF, OPERATOR)), 1)
        self.assertEqual(judge('\n'.join([*server('sairo-api-1', OFF, MEMBER), 'end reached']), SHA, False)[0], 1)
        self.assertEqual(judge('end reached', SHA, False)[0], 1)

    def test_other_image(self):
        self.assertEqual(self.code(OFF, member=server('sairo-api-1', OFF, MEMBER, 'cd' * 20)), 1)

    def test_no_last_line(self):
        self.assertEqual(self.code(OFF, last=''), 4)
        self.assertEqual(judge('', SHA, False)[0], 4)


if __name__ == '__main__':
    unittest.main()
