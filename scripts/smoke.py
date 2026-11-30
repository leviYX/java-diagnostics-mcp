#!/usr/bin/env python3
"""Real stdio MCP + isolated JVM integration test. Python 3.8+, no dependencies."""
import argparse, json, os, pathlib, queue, subprocess, threading, time

ROOT = pathlib.Path(__file__).resolve().parent.parent

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--async-profiler', action='store_true')
    options = ap.parse_args()
    env = os.environ.copy()
    if not env.get('JAVA_HOME') and os.uname().sysname == 'Darwin':
        env['JAVA_HOME'] = subprocess.check_output(['/usr/libexec/java_home', '-v', '21'], text=True).strip()
    java = str(pathlib.Path(env['JAVA_HOME']) / 'bin/java') if env.get('JAVA_HOME') else 'java'
    javac = str(pathlib.Path(env['JAVA_HOME']) / 'bin/javac') if env.get('JAVA_HOME') else 'javac'
    jcmd = str(pathlib.Path(env['JAVA_HOME']) / 'bin/jcmd') if env.get('JAVA_HOME') else 'jcmd'
    subprocess.run([javac, '-d', str(ROOT/'target/example'), str(ROOT/'examples/DiagnosticWorkload.java')], check=True)
    workload = subprocess.Popen([java, '-cp', str(ROOT/'target/example'), 'DiagnosticWorkload'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    server = None
    try:
        assert 'PID=' in workload.stdout.readline()
        server = subprocess.Popen([str(ROOT/'scripts/run.sh')], cwd=ROOT, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
        lines = queue.Queue()
        def read():
            for line in server.stdout: lines.put(line)
        threading.Thread(target=read, daemon=True).start()
        errors=[]
        def err():
            for line in server.stderr: errors.append(line)
        threading.Thread(target=err, daemon=True).start()
        seq=0
        def rpc(method, params, notification=False):
            nonlocal seq
            seq+=1
            payload={'jsonrpc':'2.0','method':method,'params':params}
            if not notification: payload['id']=seq
            server.stdin.write(json.dumps(payload)+'\n');server.stdin.flush()
            if notification:return
            end=time.monotonic()+60
            while time.monotonic()<end:
                try: line=lines.get(timeout=1)
                except queue.Empty:
                    if server.poll() is not None:raise AssertionError('Server exited: '+''.join(errors))
                    continue
                message=json.loads(line)
                if message.get('id')==seq:
                    if 'error' in message: raise AssertionError(message)
                    return message['result']
            raise AssertionError('MCP request timeout: '+method+' '+''.join(errors))
        def tool(name,args=None,expect_error=False):
            r=rpc('tools/call', {'name':name,'arguments':args or {}})
            if expect_error:
                assert r.get('isError'),r
                return r
            assert not r.get('isError'),r
            return r.get('structuredContent') or json.loads(r['content'][0]['text'])
        init=rpc('initialize',{'protocolVersion':'2025-06-18','capabilities':{},'clientInfo':{'name':'diagnostics-smoke','version':'1'}})
        rpc('notifications/initialized',{},True)
        assert init['serverInfo']['name']=='java-diagnostics-mcp'
        assert len(rpc('tools/list',{})['tools'])==9
        assert rpc('resources/templates/list',{})['resourceTemplates']
        assert any(x['pid']==workload.pid for x in tool('list_java_processes')['processes'])
        assert 'vmVersion' in tool('get_jvm_info',{'pid':workload.pid})
        tool('start_capture',{'pid':workload.pid,'engine':'jfr','duration':301},True)
        tool('get_capture_status',{'task_id':'../unknown'},True)
        def wait(ident,desired):
            end=time.monotonic()+45
            while time.monotonic()<end:
                s=tool('get_capture_status',{'task_id':ident})
                if s['state']==desired:return s
                assert s['state']!='FAILED',s
                time.sleep(.15)
            raise AssertionError('Capture timeout '+str(s))
        engines=[('jfr','cpu')]
        if options.async_profiler:
            assert tool('get_capabilities')['asyncProfilerConfigured']
            engines += [('async-profiler',e) for e in ('cpu','wall','alloc')]
        for engine,event in engines:
            c=tool('start_capture',{'pid':workload.pid,'engine':engine,'event':event,'duration':3})
            ident=c['id'];wait(ident,'COMPLETED')
            report=tool('analyze_capture',{'capture_id':ident})
            assert report['eventsRead']>0,report
            if engine=='async-profiler':
                key={'cpu':'cpuHotStacks','wall':'wallHotStacks','alloc':'allocation'}[event]
                assert report[key],report
                if event=='alloc': assert report[key]['estimatedOrSampledBytes']>0,report
                elif event in ('cpu','wall'): assert report[key][0]['value']>0,report
                if event=='wall': assert not report['cpuHotStacks'],report
                a=tool('get_artifact',{'capture_id':ident,'artifact_type':'flamegraph'})
                assert pathlib.Path(a['path']).read_text().lower().find('<html')>=0,a
            for kind in ('recording','report'):
                a=tool('get_artifact',{'capture_id':ident,'artifact_type':kind})
                assert a['bytes']>0
                rr=rpc('resources/read',{'uri':a['uri']})
                assert rr['contents'][0]['text']
            print('PASS',engine,event,'events=',report['eventsRead'],'id=',ident)
        c=tool('start_capture',{'pid':workload.pid,'engine':'jfr','duration':30})
        wait(c['id'],'RUNNING');tool('stop_capture',{'task_id':c['id']});wait(c['id'],'COMPLETED')
        assert len(tool('list_captures')['captures'])==len(engines)+1
        # EOF must close the server and stop a still-active owned recording.
        c=tool('start_capture',{'pid':workload.pid,'engine':'jfr','duration':30})
        wait(c['id'],'RUNNING');server.stdin.close();server.wait(timeout=25)
        assert server.returncode==0,''.join(errors)
        check=subprocess.check_output([jcmd,str(workload.pid),'JFR.check'],text=True)
        assert 'mcp_' not in check,check
        print('PASS manual stop, EOF cleanup, JSON-RPC, resources, input errors')
        if options.async_profiler:
            # A native timeout must finish recording even if the MCP server is SIGKILLed.
            server = subprocess.Popen([str(ROOT/'scripts/run.sh')], cwd=ROOT, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
            lines = queue.Queue()
            threading.Thread(target=read, daemon=True).start()
            threading.Thread(target=err, daemon=True).start()
            rpc('initialize',{'protocolVersion':'2025-06-18','capabilities':{},'clientInfo':{'name':'watchdog-smoke','version':'1'}})
            rpc('notifications/initialized',{},True)
            output=pathlib.Path(tool('get_capabilities')['outputDirectory'])
            c=tool('start_capture',{'pid':workload.pid,'engine':'async-profiler','event':'cpu','duration':2})
            wait(c['id'],'RUNNING')
            server.kill();server.wait(timeout=5)
            asprof=env.get('ASPROF_PATH') or (ROOT/'.tools/asprof-path').read_text().strip()
            deadline=time.monotonic()+10
            while time.monotonic()<deadline:
                status=subprocess.check_output([asprof,'status',str(workload.pid)],stderr=subprocess.STDOUT,text=True)
                if 'not active' in status.lower():break
                time.sleep(.3)
            assert 'not active' in status.lower(),status
            assert (output/c['id']/'recording.jfr').stat().st_size>0
            print('PASS async-profiler native watchdog after MCP SIGKILL')
    finally:
        if server and server.poll() is None:
            server.terminate()
            try:server.wait(timeout=25)
            except subprocess.TimeoutExpired:server.kill();server.wait()
        workload.terminate();workload.wait(timeout=10)

if __name__=='__main__':main()
