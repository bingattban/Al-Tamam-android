"""Real edit adapter integration using ONLY the existing disposable runner connection."""
import json
from uuid import uuid4

from attendance_edit_gateway import execute_edit, EditUnconfirmed, PROTOCOL
from fence_gateway import digest


def run(connect, *, issuer, verifier, sign, root_claims, admin_claims, org,
        employee, day, present, absent, check, deferred_failure, execution_connect=None, http_call=None, receipt_http_call=None):
    execution = execution_connect or connect
    def call(req, claims, factory=execution):
        if http_call is not None and factory is execution:
            return http_call(req, claims)
        return json.loads(execute_edit(json.dumps(req).encode(), sign(claims),
            issuer=issuer, verify_jwt=verifier, connect=factory,
            restricted_execution=execution_connect is not None))

    def begin(claims):
        req = dict(protocol=PROTOCOL,action='begin',request_id=str(uuid4()),
            organization_id=org, actor_user_id=claims['sub'],session_id=claims['session_id'],
            employee_id=employee,official_date=day.isoformat())
        result=call(req,claims)
        check(result['result']=='opened','Edit ticket not opened')
        return req,result

    def submission(req, opened, status):
        req=dict(req,action='submit',request_id=str(uuid4()),ticket_id=opened['ticket_id'],
            expected_revision=opened['revision'],status_id=status,content_digest=digest('attendance-status-v1',status))
        req['operation_id']=digest('attendance-sync-v1',org,employee,req['official_date'],
            req['expected_revision'],req['content_digest'])
        return req

    def snapshot():
        with connect() as conn:
            state=conn.execute('select revision,status_id::text from public.at_attendance where organization_id=%s and employee_id=%s and official_date=%s',(org,employee,day)).fetchone()
            count=conn.execute('select count(*) from at_private.attendance_receipts where organization_id=%s',(org,)).fetchone()[0]
            return state,count

    original=snapshot()
    root,opened=begin(root_claims)
    admin,admin_opened=begin(admin_claims)
    check(opened['revision']==admin_opened['revision'],'Edit bases differ')
    # Choose the status not currently recorded, then use the exact same request
    # to recover from a genuine deferred commit failure and confirm replay.
    desired=absent if opened['current_status_id']==present else present
    # Existing fence fixtures may reserve particular operation IDs. The caller
    # supplies a fresh synthetic employee with no prior attendance or fences.
    req=submission(root,opened,desired)
    failure=deferred_failure(execution())
    try:
        call(req,root_claims,lambda:failure)
    except EditUnconfirmed:
        check(failure.commit_sqlstate=='23505','Edit did not reach real commit failure')
    else:
        raise RuntimeError('Failed commit acknowledged')
    check(snapshot()==original,'Failed edit leaked receipt or attendance')
    committed=call(req,root_claims)
    check(committed['result']=='committed' and int(committed['revision'])==int(opened['revision'])+1,'Edit receipt mismatch')
    saved=snapshot()
    check(saved[1]==original[1]+1,'Exactly one new receipt required')
    check(saved[0]==(int(committed['revision']),desired),'Committed attendance mismatch')
    check(call(req,root_claims)==committed and snapshot()==saved,'Replay changed attendance')
    stale=submission(admin,admin_opened,present if desired==absent else absent)
    conflict=call(stale,admin_claims)
    check(conflict['result']=='conflict' and conflict['previous_role']=='super_admin'
          and conflict['can_override'] is False and snapshot()==saved,'Conflict provenance or role mismatch')
    try:
        call(dict(stale,confirm_revision=committed['revision']),admin_claims)
    except EditUnconfirmed:
        pass
    else:
        raise RuntimeError('Unreviewed override accepted')
    check(snapshot()==saved,'Rejected override changed attendance')
    again, next_ticket = begin(root_claims)
    update = submission(again,next_ticket,absent if desired==present else present)
    updated=call(update,root_claims)
    check(updated['result']=='committed' and updated['revision']=='2','Existing attendance update failed')
    check(snapshot()==((2,update['status_id']),saved[1]+1),'Updated attendance or receipt mismatch')
    # Use the same explicitly selected principal as the edit adapter.
    from attendance_receipt_gateway import lookup, ReceiptUnconfirmed, PROTOCOL as RECEIPT_PROTOCOL
    lookup_req = {k:req[k] for k in ('organization_id','actor_user_id','session_id',
        'employee_id','official_date','expected_revision','content_digest','operation_id')}
    lookup_req.update(protocol=RECEIPT_PROTOCOL,action='lookup',request_id=str(uuid4()))
    def read_receipt(request, claims):
        if receipt_http_call is not None:
            return receipt_http_call(request, claims)
        return json.loads(lookup(json.dumps(request).encode(),sign(claims),
            issuer=issuer,verify_jwt=verifier,connect=execution,
            restricted_execution=execution_connect is not None))
    final = snapshot()
    receipt = read_receipt(lookup_req,root_claims)
    check(receipt==dict(lookup_req,result='committed',revision=committed['revision']),
          'Historical committed receipt not recovered after later revision')
    foreign = dict(lookup_req,actor_user_id=admin_claims['sub'],session_id=admin_claims['session_id'])
    missing = dict(lookup_req,content_digest=digest('attendance-status-v1',str(uuid4())))
    missing['operation_id']=digest('attendance-sync-v1',org,employee,missing['official_date'],
        missing['expected_revision'],missing['content_digest'])
    for request, claims in ((foreign,admin_claims),(missing,root_claims),(lookup_req,admin_claims)):
        try:
            read_receipt(request,claims)
        except ReceiptUnconfirmed:
            pass
        else:
            raise RuntimeError('Unowned or missing receipt acknowledged')
    check(snapshot()==final,'Receipt lookup changed attendance or receipt count')
    if execution_connect is not None:
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import padding, rsa
        from attendance_receipt_attestation import ReceiptAttestor
        signing_key=rsa.generate_private_key(public_exponent=65537,key_size=3072)
        deployment='a'*64
        attestor=ReceiptAttestor(deployment,signing_key)
        raw,signature=attestor.read(json.dumps(lookup_req).encode(),sign(root_claims),
            issuer=issuer,verify_jwt=verifier,connect=execution)
        check(json.loads(raw)==receipt,'Signed restricted receipt mismatch')
        signing_key.public_key().verify(signature,
            b'altamam-receipt-attestation-v1\n'+deployment.encode()+b'\n'+raw,
            padding.PKCS1v15(),hashes.SHA256())
        check(snapshot()==final,'Attestation changed durable attendance or receipts')
        print('PASS: signed receipt after real restricted PostgreSQL lookup',flush=True)
    print('PASS: real receipt recovery, missing/foreign denial and no mutation',flush=True)
    print('PASS: real edit adapter commit, rollback, replay, role conflict and update'
          + (' under limited login' if execution_connect is not None else ' under owner reference'),flush=True)
