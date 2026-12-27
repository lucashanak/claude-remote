import json,sys,re,itertools,os,glob
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
D=sys.argv[2]; n=itertools.count(1)
def ev(w,e,d): w.write(f"event: {e}\ndata: {json.dumps(d)}\n\n".encode()); w.flush()
class H(BaseHTTPRequestHandler):
    def log_message(*a): pass
    def do_GET(s): s.send_response(404); s.send_header('content-length','0'); s.end_headers()
    do_HEAD=do_GET
    def do_POST(s):
        b=json.loads(s.rfile.read(int(s.headers['content-length'])) or b'{}')
        if 'messages' not in s.path or 'count_tokens' in s.path:
            o=b'{"input_tokens":10}'; s.send_response(200); s.send_header('content-type','application/json'); s.send_header('content-length',str(len(o))); s.end_headers(); s.wfile.write(o); return
        blocks=[]
        for x in reversed(b.get('messages',[])):
            if x['role']=='assistant': break
            if x['role']=='user':
                c=x['content']; blocks=([{'type':'text','text':c}] if isinstance(c,str) else c)+blocks
        res=[y for y in blocks if y.get('type')=='tool_result']
        li=max([i for i,y in enumerate(blocks) if y.get('type')=='tool_result'] or [-1]); txt='\n'.join(y.get('text','') for y in blocks[li+1:] if y.get('type')=='text')
        main=len(b.get('tools',[]))>3
        if main: json.dump(b['tools'],open(D+'/tools.json','w'))
        if main and res: open(D+'/results.log','a').write(json.dumps({'res':[y.get('content') for y in res],'err':[y.get('is_error') for y in res],'txt':[y['text'][:300] for y in blocks if y.get('type')=='text' and not y['text'].startswith('<system-reminder')]},ensure_ascii=False)+'\n')
        m=re.findall(r'SCEN=(\w+)',txt) if main else None
        full=bool(m and m[-1]=='UB') # a context this full makes Claude compact it; what goes on after that is COMPACTED
        if main and not m and 'continued from a previous' in txt: m=['COMPACTED']
        tools=json.load(open(D+'/scen.json'))[m[-1]] if m else []
        if main and res and not m and 'plan mode' in str(res[-1].get('content')).lower() and os.path.exists(D+'/eplan') and not os.path.exists(D+'/eplan2'): open(D+'/eplan2','w').close(); tools='PLAN'
        if m and m[-1]=='EPLAN': open(D+'/eplan','w').close()
        if tools=='PLAN' or 'PLAN' in tools:
            pm=re.findall(r'(/[^\s\\"`\']*?/plans/[A-Za-z0-9._-]+\.md)',json.dumps(b))
            if pm:
                os.makedirs(os.path.dirname(pm[-1]),exist_ok=True); open(pm[-1],'w').write('# Plan tlacitka\n\n1. Zmenit barvu.\n2. Spustit testy.\n')
            plan=['ExitPlanMode',{"plan":"# Plan tlacitka\n\n1. Zmenit barvu.\n2. Spustit testy."}]; tools=[plan] if tools=='PLAN' else [plan if x=='PLAN' else x for x in tools]
        i=next(n)
        s.send_response(200); s.send_header('content-type','text/event-stream'); s.end_headers(); w=s.wfile
        try:
            ev(w,'message_start',{"type":"message_start","message":{"id":f"msg_{i}","type":"message","role":"assistant","model":b.get('model'),"content":[],"stop_reason":None,"stop_sequence":None,"usage":{"input_tokens":985000 if full else 5,"output_tokens":1}}})
            k=0
            if not tools:
                ev(w,'content_block_start',{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}})
                ev(w,'content_block_delta',{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hotovo"}})
                ev(w,'content_block_stop',{"type":"content_block_stop","index":0})
            for k,(name,inp) in enumerate(tools):
                ev(w,'content_block_start',{"type":"content_block_start","index":k,"content_block":{"type":"tool_use","id":f"toolu_{i}_{k}","name":name,"input":{}}})
                ev(w,'content_block_delta',{"type":"content_block_delta","index":k,"delta":{"type":"input_json_delta","partial_json":json.dumps(inp)}})
                ev(w,'content_block_stop',{"type":"content_block_stop","index":k})
            ev(w,'message_delta',{"type":"message_delta","delta":{"stop_reason":'tool_use' if tools else 'end_turn',"stop_sequence":None},"usage":{"output_tokens":3}})
            ev(w,'message_stop',{"type":"message_stop"})
        except BrokenPipeError: pass
ThreadingHTTPServer(('127.0.0.1',int(sys.argv[1])),H).serve_forever()
