using System;
using System.Text;

namespace FileManagerStorageConsole.Tests
{
    internal static class Program
    {
        [STAThread]
        private static int Main(string[] args)
        {
            Console.OutputEncoding = Encoding.UTF8;
            TlsBootstrap.Configure();
            if (args.Length == 2 && args[0] == "--remote-reliability-e2e")
                return RemoteReliabilityEndToEndTests.Run(args[1]);
            if (args.Length != 0)
            {
                Console.Error.WriteLine("用法：FileManagerStorageConsole.Tests.exe [--remote-reliability-e2e <绝对路径配置.json>]");
                return 2;
            }

            int passed = 0, failed = 0;
            void Test(string name, Action action)
            {
                try
                {
                    action();
                    ++passed;
                    Console.WriteLine("PASS " + name);
                }
                catch (Exception ex)
                {
                    ++failed;
                    Console.Error.WriteLine("FAIL " + name + Environment.NewLine + ex);
                }
            }

            SecurityTests.Run(Test);
            PayloadTests.Run(Test);
            ApiTests.Run(Test);
            TlsIntegrationTests.Run(Test);
            AgentEndToEndTests.Run(Test);
            RemoteAgentInstallTests.Run(Test);
            RemoteAgentInstallDialogTests.Run(Test);
            ConsoleUiTests.Run(Test);
            Console.WriteLine($"{passed + failed} tests: {passed} passed, {failed} failures");
            return failed == 0 ? 0 : 1;
        }
    }
}
