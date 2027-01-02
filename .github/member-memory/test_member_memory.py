import unittest

from member_memory import judge


def text(left=3800, swap=47, member='900MiB', heap=1024, restarts=0, killed='false', state='running', more=()):
    return '\n'.join([f'H|{left}|{swap}', f'S|sairo-api-1|{member}|{heap}|{restarts}|{killed}|{state}', 'S|sairo-api-ops-1|700MiB|384|0|false|running', *more, 'end reached'])


FOUR = ('S|sairo-api-alt-1|900MiB|1024|0|false|running', 'S|sairo-api-ops-alt-1|700MiB|384|0|false|running')


class MemberMemoryTest(unittest.TestCase):
    def code(self, **words):
        return judge(text(**words))[0]

    def test_normal(self):
        self.assertEqual(judge(text()), (0, ['정상']))

    def test_member(self):
        self.assertEqual([self.code(member=f'{size}MiB') for size in (1699, 1700, 1849, 1850)], [0, 1, 1, 2])
        self.assertEqual(self.code(member='1.7GiB'), 1)
        self.assertEqual([self.code(heap=640, member=f'{size}MiB') for size in (1315, 1316, 1465, 1466)], [0, 1, 1, 2])

    def test_host(self):
        self.assertEqual([self.code(left=size) for size in (2600, 2599, 2200, 2199)], [0, 1, 1, 2])

    def test_host_is_only_noted_with_four_servers(self):
        code, said = judge(text(left=900, more=FOUR))
        self.assertEqual(code, 0)
        self.assertIn('900MB', said[0])

    def test_swap(self):
        self.assertEqual([self.code(swap=size) for size in (299, 300)], [0, 1])

    def test_restart(self):
        self.assertEqual(self.code(restarts=1), 3)
        self.assertEqual(self.code(killed='true'), 3)
        self.assertEqual(self.code(state='restarting'), 3)
        self.assertEqual(self.code(restarts=1, left=2000), 3)
        self.assertEqual(self.code(restarts=1, member='0B', state='restarting'), 3)
        self.assertEqual(self.code(member='448KiB'), 0)

    def test_unreadable(self):
        whole = text()
        for broken in ('', whole.replace('end reached', ''), whole.replace('900MiB', ''), whole.replace('H|', ''), whole.replace('S|sairo-api-1|', 'S|sairo-api-ops-1|'),
                       '\n'.join(line for line in whole.splitlines() if 'ops' not in line)):
            self.assertEqual(judge(broken)[0], 4, broken)


if __name__ == '__main__':
    unittest.main()
